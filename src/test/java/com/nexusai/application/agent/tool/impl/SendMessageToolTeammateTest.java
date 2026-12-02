package com.nexusai.application.agent.tool.impl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.nexusai.application.agent.agent.SessionCwdHolder;
import com.nexusai.application.agent.messaging.MessageRecipientResolver;
import com.nexusai.application.agent.permission.PermissionMode;
import com.nexusai.application.agent.subagent.AgentNameRegistry;
import com.nexusai.application.agent.subagent.AutonomousAgentLoop;
import com.nexusai.application.agent.tasks.BackgroundTask;
import com.nexusai.application.agent.tasks.BackgroundTaskRunner;
import com.nexusai.application.agent.tasks.BackgroundTaskStatus;
import com.nexusai.application.agent.tasks.TaskFrameworkService;
import com.nexusai.application.agent.tasks.TaskSystemConfig;
import com.nexusai.application.agent.tasks.TaskType;
import com.nexusai.application.agent.team.InProcessTeammateTaskState;
import com.nexusai.application.agent.team.SpawnInProcess;
import com.nexusai.application.agent.team.TeamHelpers;
import com.nexusai.application.agent.team.TeammateIdentity;
import com.nexusai.application.agent.team.TeammateMailbox;
import com.nexusai.application.agent.tool.AbortController;
import com.nexusai.application.agent.tool.AgentToolResult;
import com.nexusai.application.agent.tool.ToolUseBlock;
import com.nexusai.application.agent.tool.ToolUseContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * B2 + S1/S3 · SendMessageTool 的 teammate 分支：
 * <ul>
 *   <li>live → 写入收件 teammate 文件 inbox（原始 content，由 500ms 轮询消费，不双写内存队列）；</li>
 *   <li>退役 → relaunch 前清理 stale 协议帧（保留普通消息）+ in-process 重拉；</li>
 *   <li>未知名 → not-found；team-lead → 保留 lead inbox 语义。</li>
 * </ul>
 */
@DisplayName("SendMessageTool · teammate 路由与投递（inbox 持久化 / 重拉清 stale / 失败不谎报）")
class SendMessageToolTeammateTest {

    private static final String TEAM = "research-team";
    private static final String SELF = "sess-aaaaaaa1";
    private static final String AGENT_ID = "mate@" + TEAM;

    private final ObjectMapper json = new ObjectMapper();

    @TempDir
    Path tempDir;

    private SendMessageTool tool;
    private AgentNameRegistry agents;
    private AutonomousAgentLoop loop;

    @BeforeEach
    void setUp() {
        System.setProperty("nexusai.task.config-dir", tempDir.toString());
        SessionCwdHolder.set(SELF, tempDir.toAbsolutePath().normalize().toString());
        // BackgroundTask 的 outputFile 走 taskOutputPath → getOriginalCwdLayer（有会话时必须可解，
        // 否则 fail-loud）；把 originalCwd 槽也钉到临时目录。
        SessionCwdHolder.setOriginalCwd(SELF, tempDir.toAbsolutePath().normalize().toString());
        writeTeamConfig("team-lead", "mate");

        agents = new AgentNameRegistry();
        // 模拟 B1：spawn 时按 (lead 会话, 裸名) 注册，agentId = name@team
        agents.register(SELF, "mate", AGENT_ID);

        loop = newLoop();
        SpawnInProcess spawn = new SpawnInProcess((TaskFrameworkService) null);
        spawn.registry().register(loop.taskState(), loop, null);

        BackgroundTaskRunner runner = mock(BackgroundTaskRunner.class);
        when(runner.getTask(AGENT_ID)).thenReturn(Optional.of(runningTask()));

        MessageRecipientResolver resolver = new MessageRecipientResolver();
        resolver.setAgentNameRegistry(agents);

        tool = new SendMessageTool(new TeamHelpers());
        tool.setRecipientResolver(resolver);
        tool.setAgentNameRegistry(agents);
        tool.setSpawnInProcess(spawn);
        tool.setBackgroundTaskRunner(runner);
        tool.setSessionDirResolver(id -> tempDir);
        // B3 的重拉实现：生产 = SpawnInProcessTeammateRelauncher；这里用桩验证 B2 的
        // 「退役 → 重拉」分流（不是伪造成功：无 relauncher 时 resumeTeammate 会返回
        // resume_failed，见生产代码）。桩按 B3 合同返回实际重放条数。
        tool.setTeammateRelauncher((name, team, session, agentType, prompt, resumeMessages) ->
            com.nexusai.application.agent.subagent.TeammateRelauncher.TeammateRelaunchResult.resumed(
                name + "@" + team, resumeMessages == null ? 0 : resumeMessages.size()));
    }

    @AfterEach
    void tearDown() {
        SessionCwdHolder.clear(SELF);
        SessionCwdHolder.clearOriginalCwd(SELF);
        TaskSystemConfig.clearForTest();
        System.clearProperty("nexusai.task.config-dir");
    }

    @Test
    @DisplayName("live teammate → 写原始 content 落文件 inbox，不注入内存队列、不写子代理队列")
    void liveTeammate_writesRawContentToInbox_noMemoryDoubleDelivery() throws Exception {
        AgentToolResult<?> result = tool.execute(block("mate", "hello mate", "greeting"),
            teamCtx(teamContext()));

        JsonNode out = json.readTree(String.valueOf(result.data()));
        assertThat(out.get("success").asBoolean()).isTrue();
        assertThat(out.get("delivery").asText()).isEqualTo("queued");
        assertThat(out.get("agentId").asText()).isEqualTo(AGENT_ID);
        assertThat(out.get("message").asText()).isEqualTo(
            "Message queued for delivery to mate at its next tool round.");

        assertThat(inboxPath("mate")).as("运行中 teammate 投递必须落文件 inbox").exists();
        List<TeammateMailbox.TeammateMessage> inbox = TeammateMailbox.readMailbox("mate", TEAM);
        assertThat(inbox).hasSize(1);
        TeammateMailbox.TeammateMessage msg = inbox.get(0);
        assertThat(msg.from()).isEqualTo("team-lead");
        assertThat(msg.text()).as("写原始 content，不得在发送侧预先包裹 <teammate-message>")
            .isEqualTo("hello mate");
        assertThat(msg.summary()).isEqualTo("greeting");
        assertThat(msg.read()).isFalse();

        assertThat(loop.messages())
            .as("不得同时注入内存 pendingUserMessages，避免双投")
            .isEmpty();
        assertThat(agents.hasPending(AGENT_ID))
            .as("不得双写 AgentNameRegistry 队列（teammate 无消费者）").isFalse();
    }

    @Test
    @DisplayName("live teammate inbox 写入失败 → 返回可重试错误（nothing was queued），不报成功、不注入内存")
    void liveTeammate_inboxWriteFailure_returnsRetryableErrorNothingQueued() throws Exception {
        // 用非空目录占住 inbox 文件路径，使 writeToMailbox 原子替换必然失败
        Path blockedInbox = inboxPath("mate");
        Files.createDirectories(blockedInbox);
        Files.writeString(blockedInbox.resolve("blocker"), "occupied");

        AgentToolResult<?> result = tool.execute(block("mate", "hello mate", "greeting"),
            teamCtx(teamContext()));

        JsonNode out = json.readTree(String.valueOf(result.data()));
        assertThat(out.get("success").asBoolean())
            .as("writeToMailbox 失败绝不得返回成功").isFalse();
        assertThat(out.get("message").asText())
            .as("错误语义必须明确 nothing was queued 供调用方重试")
            .contains("nothing was queued");
        assertThat(loop.messages())
            .as("写盘失败时不得回落内存注入")
            .isEmpty();
    }

    @Test
    @DisplayName("退役 teammate → resume 前清理 inbox stale 协议帧，保留未读普通消息")
    void retiredTeammate_resumePrunesStaleProtocolFramesAndKeepsPlainMessages() throws Exception {
        String[] staleFrames = {
            "{\"type\":\"permission_request\",\"request_id\":\"p1\"}",
            "{\"type\":\"permission_response\",\"request_id\":\"p1\",\"subtype\":\"success\"}",
            "{\"type\":\"shutdown_request\",\"requestId\":\"s1\",\"from\":\"team-lead\",\"timestamp\":\"2026-01-01T00:00:00.000Z\"}",
            "{\"type\":\"shutdown_approved\",\"requestId\":\"s1\",\"from\":\"mate\",\"timestamp\":\"2026-01-01T00:00:00.000Z\"}",
            "{\"type\":\"shutdown_rejected\",\"requestId\":\"s2\",\"from\":\"mate\",\"reason\":\"busy\",\"timestamp\":\"2026-01-01T00:00:00.000Z\"}",
            "{\"type\":\"plan_approval_request\",\"requestId\":\"pl1\"}",
            "{\"type\":\"plan_approval_response\",\"requestId\":\"pl1\",\"approve\":true}",
            "{\"type\":\"mode_set_request\",\"mode\":\"default\",\"from\":\"team-lead\"}",
            "{\"type\":\"team_permission_update\",\"toolName\":\"Bash\"}",
            "{\"type\":\"teammate_terminated\",\"agentId\":\"mate@research-team\"}"
        };
        for (String frame : staleFrames) {
            TeammateMailbox.writeToMailbox("mate",
                TeammateMailbox.TeammateMessage.of("team-lead", frame, TeammateMailbox.isoNow(), null),
                TEAM);
        }
        TeammateMailbox.writeToMailbox("mate",
            TeammateMailbox.TeammateMessage.of("team-lead", "keep this plain message", TeammateMailbox.isoNow(), null),
            TEAM);

        BackgroundTaskRunner runner = mock(BackgroundTaskRunner.class);
        when(runner.getTask(AGENT_ID)).thenReturn(Optional.empty());
        tool.setBackgroundTaskRunner(runner);
        agents.retireAgent(SELF, "mate", AGENT_ID, "completed", null);

        AgentToolResult<?> result = tool.execute(block("mate", "continue please", "continue"),
            teamCtx(teamContext()));

        JsonNode out = json.readTree(String.valueOf(result.data()));
        assertThat(out.get("success").asBoolean()).isTrue();

        List<TeammateMailbox.TeammateMessage> after = TeammateMailbox.readMailbox("mate", TEAM);
        assertThat(after).hasSize(staleFrames.length + 1);
        List<TeammateMailbox.TeammateMessage> unreadAfter = after.stream()
            .filter(m -> !m.read())
            .toList();
        assertThat(unreadAfter)
            .as("stale 协议帧必须全部标已读，仅保留普通消息未读供恢复后的 runner 消费")
            .extracting(TeammateMailbox.TeammateMessage::text)
            .containsExactly("keep this plain message");
    }

    @Test
    @DisplayName("退役 teammate → 走 in-process 重拉分支（不是 subagent transcript resume），不写 inbox")
    void retiredTeammate_relaunches() throws Exception {
        BackgroundTaskRunner runner = mock(BackgroundTaskRunner.class);
        when(runner.getTask(AGENT_ID)).thenReturn(Optional.empty());
        tool.setBackgroundTaskRunner(runner);
        agents.retireAgent(SELF, "mate", AGENT_ID, "completed", null);

        AgentToolResult<?> result = tool.execute(block("mate", "continue please", "continue"),
            teamCtx(teamContext()));

        JsonNode out = json.readTree(String.valueOf(result.data()));
        assertThat(out.get("success").asBoolean()).isTrue();
        assertThat(out.get("agentId").asText()).isEqualTo(AGENT_ID);
        assertThat(out.get("message").asText())
            .contains("was not running; resumed it as an in-process teammate");
        assertThat(inboxPath("mate")).as("重拉分支不得写文件邮箱").doesNotExist();
    }

    @Test
    @DisplayName("未知名 → not-found Error，不写任何 mailbox")
    void unknownName_notFound_noMailbox() {
        AgentToolResult<?> result = tool.execute(block("ghost", "hi", "hi"), teamCtx(teamContext()));

        assertThat(String.valueOf(result.data()))
            .startsWith("Error: No agent named 'ghost' is reachable");
        assertThat(inboxPath("ghost")).doesNotExist();
    }

    @Test
    @DisplayName("team-lead → 仍写 lead inbox（不是可拉起的代理，保留邮箱语义）")
    void teamLead_staysMailbox() throws Exception {
        AgentToolResult<?> result = tool.execute(block("team-lead", "hello lead", "status"),
            teamCtx(teamContext()));

        JsonNode out = json.readTree(String.valueOf(result.data()));
        assertThat(out.get("success").asBoolean()).isTrue();
        assertThat(out.get("message").asText()).isEqualTo("Message sent to team-lead's inbox");
        assertThat(inboxPath("team-lead")).exists();
        assertThat(Files.readString(inboxPath("team-lead"))).contains("hello lead");
    }

    // ── fixtures ────────────────────────────────────────────────────────────

    private ToolUseBlock block(String to, String message, String summary) {
        ObjectNode input = json.createObjectNode();
        input.put("to", to);
        input.put("message", message);
        input.put("summary", summary);
        return new ToolUseBlock(UUID.randomUUID().toString(), "SendMessage", input);
    }

    private Path inboxPath(String agent) {
        return tempDir.resolve("teams").resolve(TEAM).resolve("inboxes").resolve(agent + ".json");
    }

    private Map<String, Object> teamContext() {
        Map<String, Object> appState = new LinkedHashMap<>();
        Map<String, Object> tc = new LinkedHashMap<>();
        tc.put("teamName", TEAM);
        tc.put("leadAgentId", "team-lead@" + TEAM);
        Map<String, Object> mate = new LinkedHashMap<>();
        mate.put("name", "mate");
        Map<String, Object> mates = new LinkedHashMap<>();
        mates.put(AGENT_ID, mate);
        tc.put("teammates", mates);
        appState.put("teamContext", tc);
        return appState;
    }

    private void writeTeamConfig(String... memberNames) {
        TeamHelpers helpers = new TeamHelpers();
        ObjectNode config = json.createObjectNode();
        config.put("name", TEAM);
        config.put("createdAt", System.currentTimeMillis());
        config.put("leadAgentId", "team-lead@" + TEAM);
        config.put("leadSessionId", SELF);
        ArrayNode members = config.putArray("members");
        for (String name : memberNames) {
            ObjectNode member = members.addObject();
            member.put("agentId", name + "@" + TEAM);
            member.put("name", name);
            member.put("joinedAt", System.currentTimeMillis());
            member.put("tmuxPaneId", "");
            member.set("subscriptions", json.createArrayNode());
        }
        helpers.writeConfig(TEAM, config.toString());
    }

    private ToolUseContext teamCtx(Map<String, Object> appState) {
        return ToolUseContext.of(
            com.nexusai.application.agent.subagent.AgentContext.createAgentId(), SELF,
            PermissionMode.DEFAULT,
            List.of(), "", AbortController.NOOP,
            List.of(), null, PermissionMode.DEFAULT, Map.of(),
            false, "", null, null, null, null,
            prev -> appState,
            updater -> {
                Map<String, Object> next = updater.apply(appState);
                appState.clear();
                appState.putAll(next);
            },
            null, null);
    }

    private AutonomousAgentLoop newLoop() {
        AutonomousAgentLoop l = new AutonomousAgentLoop();
        l.setAgentId(AGENT_ID);
        l.setAgentName("mate");
        l.setTeamName(TEAM);
        l.setTaskId("t12345678");
        l.setTaskListId(SELF);
        l.setTaskState(taskState("t12345678"));
        return l;
    }

    private InProcessTeammateTaskState taskState(String taskId) {
        TeammateIdentity identity = new TeammateIdentity(
            AGENT_ID, "mate", TEAM, null, false, SELF);
        return new InProcessTeammateTaskState(
            taskId, identity, "initial", null,
            false, "default", null,
            new ArrayList<>(), new HashSet<>(), new ArrayList<>(),
            false, false, 0, 0,
            null, null, null, new ArrayList<>());
    }

    private BackgroundTask runningTask() {
        return new BackgroundTask(
            "t12345678", TaskType.IN_PROCESS_TEAMMATE, BackgroundTaskStatus.RUNNING,
            "mate: initial", null, System.currentTimeMillis(), null, null,
            tempDir.resolve("t12345678.output").toString(), 0L, false, null, true);
    }
}
