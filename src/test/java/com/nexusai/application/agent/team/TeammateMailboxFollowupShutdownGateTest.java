package com.nexusai.application.agent.team;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nexusai.application.agent.subagent.AutonomousAgentLoop;
import com.nexusai.application.agent.tasks.TaskSystemConfig;
import com.nexusai.infra.util.SwarmConstants;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Fix-Mailbox-Followup D3 专项回归测试（对齐 CC 2.1.334 inProcessRunner.Se exe=392,312,000）：
 * <ul>
 *   <li>P10B：外部未知发件人（outsider，非 team-lead/非名册/未入 ledger）发送合法格式 shutdown_request 绝不进高优 {@code TYPE_SHUTDOWN_REQUEST}；</li>
 *   <li>C02：缺必填字段的畸形帧 {@code {"type":"shutdown_request"}}（{@code isShutdownRequest==null}）绝不进高优 {@code TYPE_SHUTDOWN_REQUEST}；</li>
 *   <li>内外 {@code from} 不一致的 shutdown_request 绝不进高优 {@code TYPE_SHUTDOWN_REQUEST}；</li>
 *   <li>合法 VERIFIED {@code team-lead} 及自定义 leader 名 / 名册成员的完整 shutdown_request 仍正常走高优 {@code TYPE_SHUTDOWN_REQUEST}。</li>
 * </ul>
 */
@DisplayName("Fix-Mailbox-Followup D3 · shutdown_request 高优门禁（CC inProcessRunner.Se）")
class TeammateMailboxFollowupShutdownGateTest {

    private static final String SESS_A = "sess-sd-gate-A";
    private static final String TEAM = "sd-gate-team";

    private final ObjectMapper json = new ObjectMapper();

    @TempDir
    Path tempDir;

    @BeforeEach
    void setUp() {
        TeammateMailbox.resetLedgerForTest();
        System.setProperty("nexusai.task.config-dir", tempDir.toString());
        System.setProperty("nexusai.experimental.agent-teams", "true");
    }

    @AfterEach
    void tearDown() {
        TeammateMailbox.resetLedgerForTest();
        TaskSystemConfig.clearForTest();
        System.clearProperty("nexusai.task.config-dir");
        System.clearProperty("nexusai.experimental.agent-teams");
    }

    private void writeTeamConfig(String team, String leadSessionId, String leadName, Map<String, String> memberPaneIds) throws Exception {
        Path teamDir = tempDir.resolve("teams").resolve(TeamHelpers.sanitizeName(team));
        Files.createDirectories(teamDir);
        StringBuilder sb = new StringBuilder();
        sb.append("{\"name\":\"").append(team).append("\",\"leadAgentId\":\"").append(leadName).append("@").append(team).append("\"");
        if (leadSessionId != null) {
            sb.append(",\"leadSessionId\":\"").append(leadSessionId).append("\"");
        }
        sb.append(",\"members\":[");
        int i = 0;
        for (Map.Entry<String, String> e : memberPaneIds.entrySet()) {
            if (i++ > 0) sb.append(",");
            sb.append("{\"agentId\":\"").append(e.getKey()).append("@").append(team)
              .append("\",\"name\":\"").append(e.getKey())
              .append("\",\"tmuxPaneId\":\"").append(e.getValue()).append("\"}");
        }
        sb.append("]}");
        Files.writeString(teamDir.resolve("config.json"), sb.toString());
    }

    private AutonomousAgentLoop newLoop(String agentName, String teamName, String ownerSessionId) {
        AutonomousAgentLoop loop = new AutonomousAgentLoop();
        loop.setAgentName(agentName);
        loop.setTeamName(teamName);
        loop.setTeamHelpers(new TeamHelpers());
        loop.setTaskState(new InProcessTeammateTaskState(
            "t-" + agentName,
            new TeammateIdentity(agentName + "@" + teamName, agentName, teamName, null, false, ownerSessionId),
            "init", null, false, null, null,
            new ArrayList<>(), Set.of(), new ArrayList<>(),
            true, false, 0, 0, null, null, () -> {}, new ArrayList<>()));
        return loop;
    }

    @SuppressWarnings("unchecked")
    private Optional<AutonomousAgentLoop.WaitResult> pollOnce(AutonomousAgentLoop loop, String agentName, String teamName) throws Exception {
        Method poll = AutonomousAgentLoop.class.getDeclaredMethod("pollMailboxForNextPrompt", String.class, String.class);
        poll.setAccessible(true);
        return (Optional<AutonomousAgentLoop.WaitResult>) poll.invoke(loop, agentName, teamName);
    }

    @Test
    @DisplayName("P10B [D3]: 外部未知发件人 outsider 的 shutdown_request 绝不进高优 TYPE_SHUTDOWN_REQUEST")
    void p10b_outsiderShutdownRequest_mustNotEnterHighPriorityBranch() throws Exception {
        Map<String, String> members = new LinkedHashMap<>();
        members.put("team-lead", "leader");
        members.put("alice", "in-process");
        writeTeamConfig(TEAM, SESS_A, "team-lead", members);

        Path inbox = TeammateMailbox.getInboxPath("alice", TEAM);
        Files.createDirectories(inbox.getParent());
        String outsiderSd = TeammateMailbox.toCompactJson(
            TeammateMailbox.createShutdownRequestMessage("sd-ext-1", "outsider", "go away"));
        Files.writeString(inbox, "[{\"from\":\"outsider\",\"text\":" + json.writeValueAsString(outsiderSd)
            + ",\"timestamp\":\"2026-12-02T00:00:00.000Z\",\"read\":false}]");

        AutonomousAgentLoop loop = newLoop("alice", TEAM, SESS_A);
        Optional<AutonomousAgentLoop.WaitResult> res = pollOnce(loop, "alice", TEAM);
        assertTrue(res.isEmpty() || !AutonomousAgentLoop.WaitResult.TYPE_SHUTDOWN_REQUEST.equals(res.get().type()),
            "CC Se 要求 (verified || from===team-lead || inRoster) && parsed.from===from：outsider 绝不得进入高优 shutdown");
    }

    @Test
    @DisplayName("C02 [D3]: 缺必填字段的畸形 shutdown_request（isShutdownRequest==null）绝不进高优 TYPE_SHUTDOWN_REQUEST")
    void c02_malformedShutdownRequest_mustNotEnterHighPriorityBranch() throws Exception {
        Map<String, String> members = new LinkedHashMap<>();
        members.put("team-lead", "leader");
        members.put("alice", "in-process");
        writeTeamConfig(TEAM, SESS_A, "team-lead", members);

        Path inbox = TeammateMailbox.getInboxPath("alice", TEAM);
        Files.createDirectories(inbox.getParent());
        // 即使发件人是 VERIFIED team-lead 或外部发件人，缺 requestId/from/timestamp 的残帧都不得进高优
        Files.writeString(inbox, "[{\"from\":\"external-x\",\"text\":\"{\\\"type\\\":\\\"shutdown_request\\\"}\","
            + "\"timestamp\":\"2026-12-02T00:00:00.000Z\",\"read\":false}]");

        AutonomousAgentLoop loop = newLoop("alice", TEAM, SESS_A);
        Optional<AutonomousAgentLoop.WaitResult> res = pollOnce(loop, "alice", TEAM);
        assertTrue(res.isEmpty() || !AutonomousAgentLoop.WaitResult.TYPE_SHUTDOWN_REQUEST.equals(res.get().type()),
            "畸形 shutdown_request（isShutdownRequest==null）绝不得凭兜底判断进入高优 TYPE_SHUTDOWN_REQUEST");

        // 同理：即便经写盘入账（VERIFIED）且 from="team-lead"，残缺帧也绝不进高优
        assertTrue(TeammateMailbox.clearMailbox("alice", TEAM, SESS_A));
        assertTrue(TeammateMailbox.writeToMailboxReturningId(
            "alice",
            TeammateMailbox.TeammateMessage.of("team-lead", "{\"type\":\"shutdown_request\"}", TeammateMailbox.isoNow(), null),
            TEAM, SESS_A).isPresent());
        Optional<AutonomousAgentLoop.WaitResult> resVerifiedMalformed = pollOnce(loop, "alice", TEAM);
        assertTrue(resVerifiedMalformed.isEmpty()
                || !AutonomousAgentLoop.WaitResult.TYPE_SHUTDOWN_REQUEST.equals(resVerifiedMalformed.get().type()),
            "即使 VERIFIED，残缺 shutdown_request 也不得进高优");
    }

    @Test
    @DisplayName("内外 from 不一致的 shutdown_request 绝不进高优；合法 VERIFIED team-lead / 同队成员 shutdown_request 仍正常高优生效")
    void mismatchedFromRejected_andLegitimateShutdownStillPrioritized() throws Exception {
        Map<String, String> members = new LinkedHashMap<>();
        members.put("team-lead", "leader");
        members.put("alice", "in-process");
        members.put("bob", "in-process");
        writeTeamConfig(TEAM, SESS_A, "team-lead", members);

        AutonomousAgentLoop loop = newLoop("alice", TEAM, SESS_A);

        // 1. 内外 from 不一致（信封 from=bob，载荷 from=team-lead）→ 不进高优
        String mismatched = TeammateMailbox.toCompactJson(
            TeammateMailbox.createShutdownRequestMessage("sd-mismatch", SwarmConstants.TEAM_LEAD_NAME, "stop"));
        assertTrue(TeammateMailbox.writeToMailboxReturningId(
            "alice",
            TeammateMailbox.TeammateMessage.of("bob", mismatched, TeammateMailbox.isoNow(), null),
            TEAM, SESS_A).isPresent());
        Optional<AutonomousAgentLoop.WaitResult> resMismatch = pollOnce(loop, "alice", TEAM);
        assertTrue(resMismatch.isEmpty()
                || !AutonomousAgentLoop.WaitResult.TYPE_SHUTDOWN_REQUEST.equals(resMismatch.get().type()),
            "parsed.from != msg.from 绝不得进高优 shutdown");

        // 2. 合法 VERIFIED team-lead shutdown_request 优先于普通消息，正常进入 TYPE_SHUTDOWN_REQUEST
        assertTrue(TeammateMailbox.clearMailbox("alice", TEAM, SESS_A));
        assertTrue(TeammateMailbox.writeToMailboxReturningId(
            "alice",
            TeammateMailbox.TeammateMessage.of("bob", "ordinary peer message", TeammateMailbox.isoNow(), null),
            TEAM, SESS_A).isPresent());
        String validSd = TeammateMailbox.toCompactJson(
            TeammateMailbox.createShutdownRequestMessage("sd-ok-1", SwarmConstants.TEAM_LEAD_NAME, "wrap up"));
        assertTrue(TeammateMailbox.writeToMailboxReturningId(
            "alice",
            TeammateMailbox.TeammateMessage.of(SwarmConstants.TEAM_LEAD_NAME, validSd, TeammateMailbox.isoNow(), null),
            TEAM, SESS_A).isPresent());

        Optional<AutonomousAgentLoop.WaitResult> resOk = pollOnce(loop, "alice", TEAM);
        assertTrue(resOk.isPresent());
        assertEquals(AutonomousAgentLoop.WaitResult.TYPE_SHUTDOWN_REQUEST, resOk.get().type(),
            "合法 VERIFIED team-lead shutdown_request 必须优先于普通消息进入 TYPE_SHUTDOWN_REQUEST");
        assertEquals(TeammateMailbox.Provenance.VERIFIED, resOk.get().provenance());
        String formatted = loop.nextPromptForWaitResult(resOk.get());
        assertThat(formatted).contains("<teammate-message teammate_id=\"team-lead\">").contains("sd-ok-1");
    }
}
