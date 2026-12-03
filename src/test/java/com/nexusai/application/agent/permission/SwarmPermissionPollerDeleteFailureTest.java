package com.nexusai.application.agent.permission;

import com.nexusai.application.agent.tasks.TaskSystemConfig;
import com.nexusai.application.agent.team.LeaderPermissionBridge;
import com.nexusai.application.agent.team.SwarmLeaderPermissionDispatcher;
import com.nexusai.application.agent.team.TeamHelpers;
import com.nexusai.application.agent.team.TeammateMailbox;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Fix-Mailbox-Followup D5 专项回归测试（独立反例 P08 / P09 回流仓库）：
 * 验证权限响应/请求消费端在删除落盘失败时绝不放权/不派发、pending 保持挂起，且磁盘恢复可写后重试成功。
 */
@DisplayName("Fix-Mailbox-Followup D5 · 权限消费者删除失败绝不放权且可恢复（P08/P09 回流）")
class SwarmPermissionPollerDeleteFailureTest {

    private static final String TEAM = "perm-delfail-team";
    private static final String OWNER_SESSION = "sess-perm-delfail";

    @TempDir
    Path tempDir;

    @BeforeEach
    void setUp() throws Exception {
        TeammateMailbox.resetLedgerForTest();
        SwarmPermissionPoller.clearAllPendingCallbacks();
        System.setProperty("nexusai.task.config-dir", tempDir.toString());
        System.setProperty("nexusai.experimental.agent-teams", "true");
        System.setProperty("nexusai.team.name", TEAM);
        writeTeamConfig();
    }

    @AfterEach
    void tearDown() {
        TeammateMailbox.resetLedgerForTest();
        SwarmPermissionPoller.clearAllPendingCallbacks();
        LeaderPermissionBridge.unregisterLeaderToolUseConfirmQueue(OWNER_SESSION);
        TaskSystemConfig.clearForTest();
        System.clearProperty("nexusai.task.config-dir");
        System.clearProperty("nexusai.experimental.agent-teams");
        System.clearProperty("nexusai.team.name");
        System.clearProperty("nexusai.agent.name");
    }

    private void writeTeamConfig() throws Exception {
        Path teamDir = tempDir.resolve("teams").resolve(TeamHelpers.sanitizeName(TEAM));
        Files.createDirectories(teamDir);
        String cfg = "{\"name\":\"" + TEAM + "\",\"leadAgentId\":\"team-lead@" + TEAM
            + "\",\"leadSessionId\":\"" + OWNER_SESSION + "\",\"members\":["
            + "{\"agentId\":\"team-lead@" + TEAM + "\",\"name\":\"team-lead\",\"tmuxPaneId\":\"leader\"},"
            + "{\"agentId\":\"worker-a@" + TEAM + "\",\"name\":\"worker-a\",\"tmuxPaneId\":\"in-process\"}]}";
        Files.writeString(teamDir.resolve("config.json"), cfg);
    }

    @Test
    @DisplayName("P08 [D5]: permission_response 删除失败绝不调用 onAllow，pending 保持挂起并在恢复可写后成功放权")
    void p08_permissionResponseDeleteFailure_doesNotGrantAndRecovers() {
        System.setProperty("nexusai.agent.name", "worker-a");
        AtomicBoolean allowed = new AtomicBoolean(false);
        SwarmPermissionPoller.registerPermissionCallback("req-del-fail-1", "tu-df-1",
            r -> allowed.set(true), err -> {});

        String okResp = TeammateMailbox.toCompactJson(
            TeammateMailbox.createPermissionResponseMessage("req-del-fail-1", "success", null, Map.of("cmd", "echo"), null));
        assertTrue(TeammateMailbox.writeToMailboxReturningId(
            "worker-a",
            TeammateMailbox.TeammateMessage.of("team-lead", okResp, TeammateMailbox.isoNow(), null),
            TEAM, OWNER_SESSION).isPresent());

        Path inbox = TeammateMailbox.getInboxPath("worker-a", TEAM);
        assertTrue(inbox.toFile().setReadOnly(), "前置：必须将 inbox 设为只读以真实触发删除写盘失败");
        try {
            new SwarmPermissionPoller().pollMailboxResponses();
            assertFalse(allowed.get(), "删除写盘失败时绝不得调用 processMailboxPermissionResponse / onAllow");
            assertTrue(SwarmPermissionPoller.hasPermissionCallback("req-del-fail-1"),
                "删除失败时 pending callback 必须保持挂起");
            assertEquals(1, TeammateMailbox.readMailbox("worker-a", TEAM).size(),
                "删除失败时原消息必须保留在磁盘");
        } finally {
            inbox.toFile().setWritable(true);
        }

        // 磁盘恢复可写后重试成功放权并删除消息
        new SwarmPermissionPoller().pollMailboxResponses();
        assertTrue(allowed.get(), "恢复可写后重试必须成功放权");
        assertFalse(SwarmPermissionPoller.hasPermissionCallback("req-del-fail-1"));
        assertTrue(TeammateMailbox.readMailbox("worker-a", TEAM).isEmpty());
    }

    @Test
    @DisplayName("P08-sandbox [D5]: sandbox_permission_response 删除失败绝不放行，恢复可写后成功放行")
    void p08_sandboxResponseDeleteFailure_doesNotGrantAndRecovers() {
        System.setProperty("nexusai.agent.name", "worker-a");
        AtomicBoolean sandboxAllowed = new AtomicBoolean(false);
        SwarmPermissionPoller.registerSandboxPermissionCallback("sb-del-fail-1", "example.com",
            allow -> sandboxAllowed.set(Boolean.TRUE.equals(allow)));

        String sbResp = TeammateMailbox.toCompactJson(
            TeammateMailbox.createSandboxPermissionResponseMessage("sb-del-fail-1", "example.com", true));
        assertTrue(TeammateMailbox.writeToMailboxReturningId(
            "worker-a",
            TeammateMailbox.TeammateMessage.of("team-lead", sbResp, TeammateMailbox.isoNow(), null),
            TEAM, OWNER_SESSION).isPresent());

        Path inbox = TeammateMailbox.getInboxPath("worker-a", TEAM);
        assertTrue(inbox.toFile().setReadOnly());
        try {
            new SwarmPermissionPoller().pollMailboxResponses();
            assertFalse(sandboxAllowed.get(), "sandbox 响应删除失败时绝不得调用 resolve(true)");
            assertTrue(SwarmPermissionPoller.hasSandboxPermissionCallback("sb-del-fail-1"));
        } finally {
            inbox.toFile().setWritable(true);
        }

        new SwarmPermissionPoller().pollMailboxResponses();
        assertTrue(sandboxAllowed.get(), "恢复可写后 sandbox 响应重试必须成功");
        assertFalse(SwarmPermissionPoller.hasSandboxPermissionCallback("sb-del-fail-1"));
        assertTrue(TeammateMailbox.readMailbox("worker-a", TEAM).isEmpty());
    }

    @Test
    @DisplayName("P09 [D5]: SwarmLeaderPermissionDispatcher 删除失败返回 0 且不推确认队列，恢复可写后正常分发")
    void p09_leaderDispatcherDeleteFailure_doesNotPushAndRecovers() {
        System.setProperty("nexusai.agent.name", "team-lead");
        AtomicReference<List<LeaderPermissionBridge.ToolUseConfirmEntry>> q = new AtomicReference<>(List.of());
        LeaderPermissionBridge.registerLeaderToolUseConfirmQueue(OWNER_SESSION, u -> q.set(u.apply(q.get())));

        String reqText = TeammateMailbox.toCompactJson(
            TeammateMailbox.createPermissionRequestMessage("pr-df-1", "worker-a", "Bash", "tu-p9", "ls", Map.of(), List.of()));
        assertTrue(TeammateMailbox.writeToMailboxReturningId(
            "team-lead",
            TeammateMailbox.TeammateMessage.of("worker-a", reqText, TeammateMailbox.isoNow(), null),
            TEAM, OWNER_SESSION).isPresent());

        SwarmLeaderPermissionDispatcher dispatcher = new SwarmLeaderPermissionDispatcher();
        dispatcher.setTeamHelpers(new TeamHelpers());
        Path leadInbox = TeammateMailbox.getInboxPath("team-lead", TEAM);
        assertTrue(leadInbox.toFile().setReadOnly());
        try {
            assertEquals(0, dispatcher.dispatchOnce(), "删除失败时必须返回 handled=0");
            assertTrue(q.get().isEmpty(), "删除失败时绝不得推送确认队列");
        } finally {
            leadInbox.toFile().setWritable(true);
        }

        assertEquals(1, dispatcher.dispatchOnce(), "恢复可写后重试必须分发成功");
        assertEquals(1, q.get().size());
        assertTrue(TeammateMailbox.readMailbox("team-lead", TEAM).isEmpty());
    }
}
