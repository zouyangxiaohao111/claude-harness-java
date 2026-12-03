package com.nexusai.application.agent.team;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nexusai.application.agent.loop.AgentLoopContext;
import com.nexusai.application.agent.permission.PermissionMode;
import com.nexusai.application.agent.permission.SwarmPermissionPoller;
import com.nexusai.application.agent.tasks.TaskSystemConfig;
import com.nexusai.application.agent.tool.AbortController;
import com.nexusai.application.agent.tool.ToolUseContext;
import com.nexusai.model.session.dto.ChatMessageDto;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Fix-Mailbox 专项测试（1/2）：磁盘 v1 信封、逐条容错解析、clearMailbox 截断与写失败回执、
 * 投递即删、旧帧并发重复多重集精确删除、权限轮询无下标左移、原 Cron 契约兼容。
 */
@DisplayName("TeammateMailbox v1 协议、容错读、原子写与精确投递即删")
class TeammateMailboxProtocolV1AndDeleteTest {

    private static final String TEAM = "v1-team";
    private static final String OWNER_SESSION = "sess-v1-owner";

    private final ObjectMapper json = new ObjectMapper();

    @TempDir
    Path tempDir;

    @BeforeEach
    void setUp() {
        TeammateMailbox.resetLedgerForTest();
        SwarmPermissionPoller.clearAllPendingCallbacks();
        System.setProperty("nexusai.task.config-dir", tempDir.toString());
        System.setProperty("nexusai.experimental.agent-teams", "true");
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

    private void writeTeamConfig(String team, String leadSessionId, String... members) throws Exception {
        Path teamDir = tempDir.resolve("teams").resolve(TeamHelpers.sanitizeName(team));
        Files.createDirectories(teamDir);
        StringBuilder sb = new StringBuilder();
        sb.append("{\"name\":\"").append(team).append("\",\"leadAgentId\":\"team-lead@").append(team).append("\"");
        if (leadSessionId != null) {
            sb.append(",\"leadSessionId\":\"").append(leadSessionId).append("\"");
        }
        sb.append(",\"members\":[");
        for (int i = 0; i < members.length; i++) {
            if (i > 0) sb.append(",");
            sb.append("{\"agentId\":\"").append(members[i]).append("@").append(team)
              .append("\",\"name\":\"").append(members[i]).append("\",\"tmuxPaneId\":\"")
              .append("team-lead".equals(members[i]) ? "leader" : "in-process").append("\"}");
        }
        sb.append("]}");
        Files.writeString(teamDir.resolve("config.json"), sb.toString());
    }

    @Test
    @DisplayName("1. v1 信封落盘含 type/msgV/msg_id 且无 verified/lead_sig；反序列化容错保留 from_plugin 与 lead_sig")
    void envelopeV1_writesExpectedFieldsWithoutSigningKey_andToleratesExternalSigAndPlugin() throws Exception {
        writeTeamConfig(TEAM, OWNER_SESSION, "team-lead", "alice");

        Optional<String> msgIdOpt = TeammateMailbox.writeToMailboxReturningId(
            "alice",
            TeammateMailbox.TeammateMessage.of("team-lead", "v1 payload", TeammateMailbox.isoNow(), "blue"),
            TEAM, OWNER_SESSION);
        assertTrue(msgIdOpt.isPresent(), "写入必须返回 msg_id");
        UUID parsedUuid = assertDoesNotThrow(() -> UUID.fromString(msgIdOpt.get()), "msg_id 必须是合法 UUID");
        assertNotNull(parsedUuid);

        Path inbox = TeammateMailbox.getInboxPath("alice", TEAM);
        JsonNode arr = json.readTree(Files.readString(inbox));
        assertEquals(1, arr.size());
        JsonNode raw = arr.get(0);
        assertEquals("message", raw.path("type").asText());
        assertEquals(1, raw.path("msgV").asInt(-1));
        assertEquals(msgIdOpt.get(), raw.path("msg_id").asText());
        assertFalse(raw.path("read").asBoolean(true));
        assertFalse(raw.has("verified"), "磁盘绝不得落盘 verified");
        assertFalse(raw.has("provenance"), "磁盘绝不得落盘 provenance");
        assertFalse(raw.has("lead_sig"), "in-process 不得生成签名或写出 lead_sig");

        // 外部写入携带 from_plugin 与 lead_sig 容错反序列化
        Path extInbox = TeammateMailbox.getInboxPath("bob", TEAM);
        Files.createDirectories(extInbox.getParent());
        Files.writeString(extInbox, "[{"
            + "\"type\":\"message\",\"from\":\"ext\",\"text\":\"signed\","
            + "\"timestamp\":\"2026-12-02T00:00:00.000Z\",\"read\":false,"
            + "\"msgV\":1,\"msg_id\":\"11111111-1111-4111-8111-111111111111\","
            + "\"from_plugin\":\"plugin-x\",\"lead_sig\":\"ZmFrZS1zaWc\"}"
            + "]");
        List<TeammateMailbox.TeammateMessage> parsed = TeammateMailbox.readMailbox("bob", TEAM);
        assertEquals(1, parsed.size());
        assertEquals("plugin-x", parsed.get(0).fromPlugin());
        assertEquals("ZmFrZS1zaWc", parsed.get(0).leadSig());
    }

    @Test
    @DisplayName("2. 逐条容错解析：保留未知字段与缺 type 旧条目、仅丢单条缺 text 坏条目；顶层非数组/语法错返回 []")
    void readMailbox_perEntryTolerant_andTopLevelCorruptSafeEmpty() throws Exception {
        Path inbox = TeammateMailbox.getInboxPath("alice", TEAM);
        Files.createDirectories(inbox.getParent());
        Files.writeString(inbox, "["
            + "{\"from\":\"a\",\"text\":\"ok-extra\",\"timestamp\":\"2026-12-02T00:00:00.000Z\",\"extra_v2\":123},"
            + "{\"from\":\"broken\",\"timestamp\":\"2026-12-02T00:00:01.000Z\"},"
            + "{\"from\":\"b\",\"text\":\"ok-legacy\",\"timestamp\":\"2026-12-02T00:00:02.000Z\"}"
            + "]");

        List<TeammateMailbox.TeammateMessage> msgs = TeammateMailbox.readMailbox("alice", TEAM);
        assertEquals(2, msgs.size(), "必须保留 2 条合法条目并仅丢弃 1 条缺 text 坏条目");
        assertEquals("ok-extra", msgs.get(0).text());
        assertEquals("message", msgs.get(0).type(), "缺 type 时必须自动补 message");
        assertEquals("ok-legacy", msgs.get(1).text());
        assertEquals("message", msgs.get(1).type());

        // 顶层非数组
        Files.writeString(inbox, "{\"not\":\"array\"}");
        assertTrue(TeammateMailbox.readMailbox("alice", TEAM).isEmpty(), "顶层非数组应返回 []");

        // 顶层截断语法坏 JSON
        Files.writeString(inbox, "[{\"from\":\"a\",\"text\":");
        assertTrue(TeammateMailbox.readMailbox("alice", TEAM).isEmpty(), "截断坏 JSON 应返回 []");
    }

    @Test
    @DisplayName("3. clearMailbox：>200 字节精确截断为 2 字节 []；ENOENT 不创建文件；写失败返回 false 且保留原盘与原 ledger")
    void clearMailbox_truncatesCleanly_noCreateOnEnoent_andPreservesOriginalOnFailure() throws Exception {
        writeTeamConfig(TEAM, OWNER_SESSION, "team-lead", "alice");

        // ENOENT 不创建文件
        Path ghost = TeammateMailbox.getInboxPath("ghost", TEAM);
        assertTrue(TeammateMailbox.clearMailbox("ghost", TEAM, OWNER_SESSION));
        assertFalse(Files.exists(ghost), "ENOENT 调用 clearMailbox 不得创建文件");

        // >200 字节截断为精确 2 字节 "[]"
        Optional<String> id1 = TeammateMailbox.writeToMailboxReturningId(
            "alice",
            TeammateMailbox.TeammateMessage.of("team-lead", "A".repeat(320), TeammateMailbox.isoNow(), null),
            TEAM, OWNER_SESSION);
        assertTrue(id1.isPresent());
        Path inbox = TeammateMailbox.getInboxPath("alice", TEAM);
        assertTrue(Files.size(inbox) > 200);

        assertTrue(TeammateMailbox.clearMailbox("alice", TEAM, OWNER_SESSION));
        byte[] afterClear = Files.readAllBytes(inbox);
        assertEquals(2, afterClear.length, "clearMailbox 后文件必须精确为 2 字节 [] 无尾部残留");
        assertEquals("[]", new String(afterClear, StandardCharsets.UTF_8));
        assertTrue(TeammateMailbox.readMailbox("alice", TEAM).isEmpty());
        assertEquals(0, TeammateMailbox.ledgerEntryCountForTest(OWNER_SESSION, inbox), "清空成功后必须 forget ledger");

        // 写失败场景：只读文件触发 AtomicFileWriter 替换失败 → 返回 false，原盘内容与原 ledger 均完好
        Optional<String> id2 = TeammateMailbox.writeToMailboxReturningId(
            "alice",
            TeammateMailbox.TeammateMessage.of("team-lead", "keep-intact", TeammateMailbox.isoNow(), null),
            TEAM, OWNER_SESSION);
        assertTrue(id2.isPresent());
        String originalContent = Files.readString(inbox);
        assertEquals(1, TeammateMailbox.ledgerEntryCountForTest(OWNER_SESSION, inbox));

        boolean madeReadOnly = inbox.toFile().setReadOnly();
        assertTrue(madeReadOnly, "测试前置：必须成功设置 inbox 文件只读以触发真实写盘失败");
        try {
            boolean cleared = TeammateMailbox.clearMailbox("alice", TEAM, OWNER_SESSION);
            assertFalse(cleared, "写盘失败时 clearMailbox 必须返回 false");
            assertEquals(originalContent, Files.readString(inbox), "写盘失败时原盘内容必须完整不变");
            assertEquals(1, TeammateMailbox.ledgerEntryCountForTest(OWNER_SESSION, inbox),
                "写盘失败时绝不得清理原 ledger");
        } finally {
            inbox.toFile().setWritable(true);
        }
    }

    @Test
    @DisplayName("4. writeToMailboxReturningId 写盘失败时原盘完整且必回滚 ledger")
    void writeFailure_preservesOriginalDiskAndRollsBackLedger() throws Exception {
        writeTeamConfig(TEAM, OWNER_SESSION, "team-lead", "alice");

        Optional<String> firstId = TeammateMailbox.writeToMailboxReturningId(
            "alice",
            TeammateMailbox.TeammateMessage.of("team-lead", "original-msg", TeammateMailbox.isoNow(), null),
            TEAM, OWNER_SESSION);
        assertTrue(firstId.isPresent());
        Path inbox = TeammateMailbox.getInboxPath("alice", TEAM);
        String originalDisk = Files.readString(inbox);
        assertEquals(1, TeammateMailbox.ledgerEntryCountForTest(OWNER_SESSION, inbox));

        boolean ro = inbox.toFile().setReadOnly();
        assertTrue(ro, "测试前置：必须成功设置 inbox 文件只读以触发真实写盘失败");
        try {
            Optional<String> failedId = TeammateMailbox.writeToMailboxReturningId(
                "alice",
                TeammateMailbox.TeammateMessage.of("team-lead", "must-fail", TeammateMailbox.isoNow(), null),
                TEAM, OWNER_SESSION);
            assertTrue(failedId.isEmpty(), "写盘失败必须返回 Optional.empty()");
            assertEquals(originalDisk, Files.readString(inbox), "写盘失败时原盘内容必须字节级完整");
            assertEquals(1, TeammateMailbox.ledgerEntryCountForTest(OWNER_SESSION, inbox),
                "失败写入的 msg_id 必须已从 ledger 回滚，仅保留原 1 条");
        } finally {
            inbox.toFile().setWritable(true);
        }

        // 目录占坑写失败同样返回 empty 且 ledger 为 0
        Path blockedInbox = TeammateMailbox.getInboxPath("blocked", TEAM);
        Files.createDirectories(blockedInbox);
        Files.writeString(blockedInbox.resolve("holder"), "x");
        Optional<String> blockedResult = TeammateMailbox.writeToMailboxReturningId(
            "blocked",
            TeammateMailbox.TeammateMessage.of("team-lead", "blocked-msg", TeammateMailbox.isoNow(), null),
            TEAM, OWNER_SESSION);
        assertTrue(blockedResult.isEmpty());
        assertEquals(0, TeammateMailbox.ledgerEntryCountForTest(OWNER_SESSION, blockedInbox));
    }

    @Test
    @DisplayName("5. 同次循环多条删除零左移：SwarmPermissionPoller 2 条连续响应 & SwarmLeaderPermissionDispatcher 2 条连续请求")
    void multiItemPollLoop_zeroIndexLeftShift() throws Exception {
        writeTeamConfig(TEAM, OWNER_SESSION, "team-lead", "worker-a");
        System.setProperty("nexusai.team.name", TEAM);

        // (A) SwarmPermissionPoller 连续 2 条 permission_response
        System.setProperty("nexusai.agent.name", "worker-a");
        AtomicInteger allowedCount = new AtomicInteger(0);
        SwarmPermissionPoller.registerPermissionCallback("req-1", "tu-1", r -> allowedCount.incrementAndGet(), e -> {});
        SwarmPermissionPoller.registerPermissionCallback("req-2", "tu-2", r -> allowedCount.incrementAndGet(), e -> {});

        String r1 = TeammateMailbox.toCompactJson(
            TeammateMailbox.createPermissionResponseMessage("req-1", "success", null, Map.of("k", "1"), null));
        String r2 = TeammateMailbox.toCompactJson(
            TeammateMailbox.createPermissionResponseMessage("req-2", "success", null, Map.of("k", "2"), null));
        assertTrue(TeammateMailbox.writeToMailbox("worker-a",
            TeammateMailbox.TeammateMessage.of("team-lead", r1, TeammateMailbox.isoNow(), null), TEAM));
        assertTrue(TeammateMailbox.writeToMailbox("worker-a",
            TeammateMailbox.TeammateMessage.of("team-lead", r2, TeammateMailbox.isoNow(), null), TEAM));

        new SwarmPermissionPoller().pollMailboxResponses();
        assertEquals(2, allowedCount.get(), "单轮 poll 必须无左移地触发全部 2 条合法响应");
        assertTrue(TeammateMailbox.readMailbox("worker-a", TEAM).isEmpty(), "消费后邮箱必须清空为 []");

        // (B) SwarmLeaderPermissionDispatcher 连续 2 条 permission_request
        System.setProperty("nexusai.agent.name", "team-lead");
        AtomicReference<List<LeaderPermissionBridge.ToolUseConfirmEntry>> queueRef =
            new AtomicReference<>(List.of());
        LeaderPermissionBridge.registerLeaderToolUseConfirmQueue(OWNER_SESSION,
            updater -> queueRef.set(updater.apply(queueRef.get())));

        String q1 = TeammateMailbox.toCompactJson(
            TeammateMailbox.createPermissionRequestMessage("pr-1", "worker-a", "Bash", "tu-p1", "ls", Map.of(), List.of()));
        String q2 = TeammateMailbox.toCompactJson(
            TeammateMailbox.createPermissionRequestMessage("pr-2", "worker-a", "Edit", "tu-p2", "ed", Map.of(), List.of()));
        assertTrue(TeammateMailbox.writeToMailbox("team-lead",
            TeammateMailbox.TeammateMessage.of("worker-a", q1, TeammateMailbox.isoNow(), null), TEAM));
        assertTrue(TeammateMailbox.writeToMailbox("team-lead",
            TeammateMailbox.TeammateMessage.of("worker-a", q2, TeammateMailbox.isoNow(), null), TEAM));

        SwarmLeaderPermissionDispatcher dispatcher = new SwarmLeaderPermissionDispatcher();
        dispatcher.setTeamHelpers(new TeamHelpers());
        int handled = dispatcher.dispatchOnce();
        assertEquals(2, handled, "单轮 dispatchOnce 必须无左移地分发全部 2 条合法请求");
        assertEquals(2, queueRef.get().size());
        assertTrue(TeammateMailbox.readMailbox("team-lead", TEAM).isEmpty(), "分发后 leader 邮箱必须清空为 []");
    }

    @Test
    @DisplayName("6. 旧帧并发重复精确删除（单条与批量多重集计数）+ 旧帧删除不误删同名新帧 + 快照删除不误删并发新消息")
    void legacyDuplicateFrames_multisetDelete_andConcurrentNewMessagePreserved() throws Exception {
        String ts = "2026-12-02T00:00:00.000Z";
        Path inbox = TeammateMailbox.getInboxPath("alice", TEAM);
        Files.createDirectories(inbox.getParent());

        // (A) 2 条完全相同的无 msg_id 旧帧 → 单条 deleteDeliveredMessage 后剩 1 条
        String dupLegacy = "["
            + "{\"from\":\"bob\",\"text\":\"ping\",\"timestamp\":\"" + ts + "\",\"read\":false},"
            + "{\"from\":\"bob\",\"text\":\"ping\",\"timestamp\":\"" + ts + "\",\"read\":false}"
            + "]";
        Files.writeString(inbox, dupLegacy);
        TeammateMailbox.TeammateMessage sample = new TeammateMailbox.TeammateMessage("bob", "ping", ts, false, null, null);
        assertTrue(TeammateMailbox.deleteDeliveredMessage("alice", TEAM, sample));
        List<TeammateMailbox.TeammateMessage> afterSingle = TeammateMailbox.readMailbox("alice", TEAM);
        assertEquals(1, afterSingle.size(), "单条旧帧删除必须仅删 1 条，保留并发重复的第 2 条");

        // (B) 2 条相同旧帧 → 批量 deleteDeliveredMessages 传 1 条样本后剩 1 条（多重集计数，绝非按 from+text 删整箱）
        Files.writeString(inbox, dupLegacy);
        assertTrue(TeammateMailbox.deleteDeliveredMessages("alice", TEAM, List.of(sample)));
        List<TeammateMailbox.TeammateMessage> afterBatch = TeammateMailbox.readMailbox("alice", TEAM);
        assertEquals(1, afterBatch.size(), "批量旧帧多重集删除 1 条样本必须保留第 2 条相同旧帧");

        // (C) 1 条旧帧(无 msg_id) + 1 条同 (from, timestamp, text) 新帧(有 msg_id) → 删旧帧绝不误删新帧
        String mixed = "["
            + "{\"from\":\"bob\",\"text\":\"ping\",\"timestamp\":\"" + ts + "\",\"read\":false},"
            + "{\"type\":\"message\",\"from\":\"bob\",\"text\":\"ping\",\"timestamp\":\"" + ts
            + "\",\"read\":false,\"msgV\":1,\"msg_id\":\"22222222-2222-4222-8222-222222222222\"}"
            + "]";
        Files.writeString(inbox, mixed);
        assertTrue(TeammateMailbox.deleteDeliveredMessage("alice", TEAM, sample));
        List<TeammateMailbox.TeammateMessage> afterMixed = TeammateMailbox.readMailbox("alice", TEAM);
        assertEquals(1, afterMixed.size(), "删除旧帧绝不得误删同文本带 msg_id 的新帧");
        assertEquals("22222222-2222-4222-8222-222222222222", afterMixed.get(0).msgId());

        // (D) 并发新写入消息不被快照批量删除误删（模拟 AgentLoopContext 读快照后、删之前有新消息写入）
        assertTrue(TeammateMailbox.clearMailbox("alice", TEAM));
        assertTrue(TeammateMailbox.writeToMailbox("alice",
            TeammateMailbox.TeammateMessage.of("bob", "first-msg", TeammateMailbox.isoNow(), null), TEAM));
        List<TeammateMailbox.TeammateMessage> snapshot = TeammateMailbox.readUnreadMessages("alice", TEAM);
        assertEquals(1, snapshot.size());
        // 并发写入第 2 条普通消息
        assertTrue(TeammateMailbox.writeToMailbox("alice",
            TeammateMailbox.TeammateMessage.of("bob", "concurrent-msg", TeammateMailbox.isoNow(), null), TEAM));
        // 仅删除先前快照
        assertTrue(TeammateMailbox.deleteDeliveredMessages("alice", TEAM, snapshot));
        List<TeammateMailbox.TeammateMessage> remaining = TeammateMailbox.readMailbox("alice", TEAM);
        assertEquals(1, remaining.size(), "快照删除绝不得误删并发新写入消息");
        assertEquals("concurrent-msg", remaining.get(0).text());

        // (E) AgentLoopContext.maybeInjectTeammateMailbox 端到端消费即删且不误留
        assertTrue(TeammateMailbox.writeToMailbox("team-lead",
            TeammateMailbox.TeammateMessage.of("alice", "report-1", TeammateMailbox.isoNow(), null), TEAM));
        Map<String, Object> appState = new LinkedHashMap<>();
        appState.put("teamContext", Map.of("teamName", TEAM));
        ToolUseContext tuc = ToolUseContext.of(
            com.nexusai.application.agent.subagent.AgentContext.createAgentId(), " ",
            PermissionMode.DEFAULT, List.of(), "", AbortController.NOOP,
            List.of(), null, PermissionMode.DEFAULT, Map.of(),
            false, "", null, null, null, null,
            prev -> appState, updater -> {}, null, null);
        List<ChatMessageDto> injected = AgentLoopContext.maybeInjectTeammateMailbox(null, null, tuc, new ArrayList<>());
        assertEquals(1, injected.size());
        assertThat(injected.get(0).content()).contains("report-1");
        assertTrue(TeammateMailbox.readMailbox("team-lead", TEAM).isEmpty(), "注入后原消息应已从磁盘删除");
    }

    @Test
    @DisplayName("7. 原 Cron 契约兼容（TeammateMessage.of 四参 + writeToMailbox 三参 boolean，有无 config.json 均兼容）& isStructuredProtocolMessage 11 类")
    void cronContractCompatibility_andElevenStructuredProtocolTypes() throws Exception {
        // 无 config.json（如 Cron AgentJobTeammateRoutingTest）
        String cronTeam = "cron-no-config-team";
        TeammateMailbox.TeammateMessage msg = TeammateMailbox.TeammateMessage.of(
            "cron", "scheduled prompt", TeammateMailbox.isoNow(), null);
        boolean ok1 = TeammateMailbox.writeToMailbox("worker-cron", msg, cronTeam);
        assertTrue(ok1, "无 config.json 时 3 参 writeToMailbox 必须正常写盘返回 true");
        List<TeammateMailbox.TeammateMessage> read1 = TeammateMailbox.readMailbox("worker-cron", cronTeam);
        assertEquals(1, read1.size());
        assertEquals("scheduled prompt", read1.get(0).text());
        assertEquals(1, read1.get(0).msgV());
        assertNotNull(read1.get(0).msgId());

        // 有 config.json（生产建队后 Cron 写）
        writeTeamConfig("cron-with-config-team", "sess-cron-lead", "team-lead", "worker-cron");
        boolean ok2 = TeammateMailbox.writeToMailbox("worker-cron",
            TeammateMailbox.TeammateMessage.of("cron", "scheduled-2", TeammateMailbox.isoNow(), null),
            "cron-with-config-team");
        assertTrue(ok2);
        List<TeammateMailbox.TeammateMessage> read2 = TeammateMailbox.readMailbox("worker-cron", "cron-with-config-team");
        assertEquals(1, read2.size());
        assertEquals(TeammateMailbox.Provenance.VERIFIED,
            TeammateMailbox.classifyProvenance(read2, "worker-cron", "cron-with-config-team", "sess-cron-lead", null)
                .get(read2.get(0)),
            "有真实 config.json 时 Cron 3 参写入自动按 configLead 入账并可验证");

        // CC 2.1.334 _G 11 种结构化协议消息（补齐 shutdown_response）
        assertTrue(TeammateMailbox.isStructuredProtocolMessage("{\"type\":\"shutdown_response\",\"request_id\":\"s1\",\"approve\":true}"),
            "isStructuredProtocolMessage 必须覆盖 CC _G 的 shutdown_response（共 11 种）");
    }
}
