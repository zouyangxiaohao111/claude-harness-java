package com.nexusai.apis.workflow;

import com.nexusai.application.agent.workflow.WorkflowService;
import com.nexusai.application.agent.workflow.progress.AgentProgress;
import com.nexusai.application.agent.workflow.progress.RunProgress;
import com.nexusai.infra.exception.GlobalExceptionHandler;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;
import java.util.concurrent.CompletableFuture;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Workflow 面板 REST 端点意图测试（W-4c 前端面板数据源）。
 *
 * <p><b>WHY（规则九 · 验证意图）</b>：CC workflow 面板直读进程内 store（TUI）；Java Web
 * 跨进程须经 HTTP 拉取。本测试钉死 {@code /api/v1/workflows/runs} 契约——①先水合历史再列全部
 * （loadPersistedRuns 前置）；②status 大写枚举归一 CC 小写值域（前端按 CC 契约消费）；
 * ③getRunAsync 内存 miss → 磁盘。这三个契约是前端面板对接的前提。
 */
class WorkflowControllerTest {

    private WorkflowController controller;
    private WorkflowService workflowService;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        workflowService = mock(WorkflowService.class);
        controller = new WorkflowController(workflowService);
        // setControllerAdvice：GlobalExceptionHandler 将 NotFoundException → 404
        //（无 advice 则 500 传播为 ServletException，MemoryControllerTest:112-114 同款模式）
        mockMvc = MockMvcBuilders.standaloneSetup(controller)
            .setControllerAdvice(new GlobalExceptionHandler())
            .build();
    }

    private static final String SESSION_A = "sess-A";
    private static final String SESSION_B = "sess-B";

    private static RunProgress completedRun() {
        return completedRun(SESSION_A);
    }

    private static RunProgress completedRun(String ownerSessionId) {
        return RunProgress.builder()
                .runId("r-1")
                .workflowName("spec")
                .status(RunProgress.Status.COMPLETED)
                .phases(List.of(new RunProgress.Phase("Doc", RunProgress.PhaseState.DONE)))
                .declaredPhases(List.of("Doc"))
                .currentPhase(null)
                .agents(List.of(new AgentProgress(1, "agent-1", "Doc", AgentProgress.Status.DONE,
                        "ok", "text", "deepseek-v4-flash", 100, 3)))
                .agentCount(1)
                .returnValue("done")
                .startedAt(1000L)
                .description("spec 工作流")
                .updatedAt(2000L)
                .ownerSessionId(ownerSessionId)
                .build();
    }

    @Test
    @DisplayName("GET /api/v1/workflows/runs?sessionId=sess-A 按会话归属返回列表")
    void listRuns_hydratesThenReturnsAll() throws Exception {
        when(workflowService.listRunsForSession(SESSION_A)).thenReturn(List.of(completedRun()));

        mockMvc.perform(get("/api/v1/workflows/runs").param("sessionId", SESSION_A))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].runId").value("r-1"))
                .andExpect(jsonPath("$[0].workflowName").value("spec"))
                .andExpect(jsonPath("$[0].status").value("completed"))
                .andExpect(jsonPath("$[0].phases[0].title").value("Doc"))
                .andExpect(jsonPath("$[0].phases[0].status").value("done"))
                .andExpect(jsonPath("$[0].agents[0].label").value("agent-1"))
                .andExpect(jsonPath("$[0].agents[0].status").value("done"))
                .andExpect(jsonPath("$[0].agentCount").value(1));

        verify(workflowService).listRunsForSession(SESSION_A);
    }

    @Test
    @DisplayName("GET /api/v1/workflows/runs 缺少 sessionId → 空列表且不回落全局")
    void listRuns_withoutSessionIdReturnsEmpty() throws Exception {
        mockMvc.perform(get("/api/v1/workflows/runs"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$").isEmpty());

        verify(workflowService, never()).listRunsForSession(null);
    }

    @Test
    @DisplayName("GET /api/v1/workflows/runs/{runId}?sessionId=sess-A 归属匹配返回单个 run")
    void getRun_returnsSingleRun() throws Exception {
        when(workflowService.getRunAsync("r-1"))
                .thenReturn(CompletableFuture.completedFuture(completedRun(SESSION_A)));

        mockMvc.perform(get("/api/v1/workflows/runs/r-1").param("sessionId", SESSION_A))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.runId").value("r-1"))
                .andExpect(jsonPath("$.status").value("completed"))
                .andExpect(jsonPath("$.returnValue").value("done"));

        verify(workflowService).getRunAsync("r-1");
    }

    @Test
    @DisplayName("GET /api/v1/workflows/runs/{runId} 跨会话/旧 run/缺失 sessionId 一律 404")
    void getRun_crossSessionOrLegacyReturnsNotFound() throws Exception {
        when(workflowService.getRunAsync("r-1"))
                .thenReturn(CompletableFuture.completedFuture(completedRun(SESSION_A)));
        when(workflowService.getRunAsync("r-legacy"))
                .thenReturn(CompletableFuture.completedFuture(completedRun(null)));

        // B 查 A 的 run → 404
        mockMvc.perform(get("/api/v1/workflows/runs/r-1").param("sessionId", SESSION_B))
                .andExpect(status().isNotFound());
        // 查旧 run（ownerSessionId=null）→ 404
        mockMvc.perform(get("/api/v1/workflows/runs/r-legacy").param("sessionId", SESSION_A))
                .andExpect(status().isNotFound());
        // 不带 sessionId → 404
        mockMvc.perform(get("/api/v1/workflows/runs/r-1"))
                .andExpect(status().isNotFound());
    }

    @Test
    @DisplayName("GET /api/v1/workflows/runs/{runId} 未命中 → 404")
    void getRun_missReturnsNotFound() throws Exception {
        when(workflowService.getRunAsync("missing"))
                .thenReturn(CompletableFuture.completedFuture(null));

        mockMvc.perform(get("/api/v1/workflows/runs/missing").param("sessionId", SESSION_A))
                .andExpect(status().isNotFound());

        verify(workflowService).getRunAsync("missing");
    }

    @Test
    @DisplayName("status 大写枚举归一 CC 小写值域（RUNNING→running / FAILED→failed / KILLED→killed）")
    void statusMappedToLowerCaseCcValueDomain() throws Exception {
        RunProgress running = completedRun().toBuilder()
                .runId("r-running").status(RunProgress.Status.RUNNING).build();
        RunProgress failed = completedRun().toBuilder()
                .runId("r-failed").status(RunProgress.Status.FAILED).build();
        RunProgress killed = completedRun().toBuilder()
                .runId("r-killed").status(RunProgress.Status.KILLED).build();
        when(workflowService.listRunsForSession(SESSION_A)).thenReturn(List.of(killed, failed, running));

        mockMvc.perform(get("/api/v1/workflows/runs").param("sessionId", SESSION_A))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].status").value("killed"))
                .andExpect(jsonPath("$[1].status").value("failed"))
                .andExpect(jsonPath("$[2].status").value("running"));
    }

    @Test
    @DisplayName("POST /api/v1/workflows/runs/{runId}/kill?sessionId=sess-A → 200 {success:true} 且下发 kill")
    void killRun_sendsKillForExistingRun() throws Exception {
        when(workflowService.getRunAsync("r-1"))
                .thenReturn(CompletableFuture.completedFuture(completedRun(SESSION_A)));

        mockMvc.perform(post("/api/v1/workflows/runs/r-1/kill").param("sessionId", SESSION_A))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true));

        verify(workflowService).kill("r-1");
    }

    @Test
    @DisplayName("POST /api/v1/workflows/runs/{runId}/kill 跨会话/旧 run/缺失 sessionId 一律 404 且不下发 kill")
    void killRun_crossSessionOrLegacyReturnsNotFound() throws Exception {
        when(workflowService.getRunAsync("r-1"))
                .thenReturn(CompletableFuture.completedFuture(completedRun(SESSION_A)));
        when(workflowService.getRunAsync("r-legacy"))
                .thenReturn(CompletableFuture.completedFuture(completedRun(null)));

        mockMvc.perform(post("/api/v1/workflows/runs/r-1/kill").param("sessionId", SESSION_B))
                .andExpect(status().isNotFound());
        mockMvc.perform(post("/api/v1/workflows/runs/r-legacy/kill").param("sessionId", SESSION_A))
                .andExpect(status().isNotFound());
        mockMvc.perform(post("/api/v1/workflows/runs/r-1/kill"))
                .andExpect(status().isNotFound());

        verify(workflowService, never()).kill("r-1");
        verify(workflowService, never()).kill("r-legacy");
    }

    @Test
    @DisplayName("POST /api/v1/workflows/runs/{runId}/kill 未命中 → 404（getRun 同款判定）")
    void killRun_missingRunReturnsNotFound() throws Exception {
        when(workflowService.getRunAsync("missing"))
                .thenReturn(CompletableFuture.completedFuture(null));

        mockMvc.perform(post("/api/v1/workflows/runs/missing/kill").param("sessionId", SESSION_A))
                .andExpect(status().isNotFound());

        verify(workflowService, never()).kill("missing");
    }
}
