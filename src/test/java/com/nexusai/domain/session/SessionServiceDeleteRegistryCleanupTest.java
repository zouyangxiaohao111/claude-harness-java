package com.nexusai.domain.session;

import com.nexusai.application.agent.AgentState;
import com.nexusai.application.agent.SessionAgentStateRegistry;
import com.nexusai.application.agent.SessionStartSeenRegistry;
import com.nexusai.application.agent.skill.SkillListingSentRegistry;
import com.nexusai.application.agent.subagent.AgentContext;
import com.nexusai.application.agent.team.LeaderPermissionBridge;
import com.nexusai.repository.session.entity.SessionRecord;
import com.nexusai.repository.session.mapper.MessageMapper;
import com.nexusai.repository.session.mapper.SessionFileMapper;
import com.nexusai.repository.session.mapper.SessionMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * [skill-listing-cc-align 2026-09-10 收尾轮] {@code SessionService.delete} 的两个注册表清理接线实测。
 *
 * <p><b>WHY（CLAUDE.md 规则 9 · 验证意图）</b>：上一轮补丁在会话删除路径新增了两处清理
 * （{@link SkillListingSentRegistry} 槽位回收 + {@link SessionAgentStateRegistry} AgentState 移除），
 * 但 {@code SessionServiceTest} 用 {@code new SessionService()} + 反射注入、两字段皆 null → 新逻辑被
 * 静默跳过，27 例全绿却一个字节都没执行（finding：delete 清理链零测试覆盖）。本类以<b>真实注册表</b>
 * 注入并断言删除后状态，钉死两处接线：
 * <ol>
 *   <li>skill_listing 槽位回收走<b>纯清理</b>入口（{@code removeSessionEntries}）—— 不残留 CLEARED
 *       （残留会让被删会话 key 复现时误整份重发，且长跑 JVM 无界增长）；</li>
 *   <li>AgentState 清理覆盖<b>双桶</b> —— sessions（String）+ 后台化 agents（String agentId）；上一版只清
 *       sessions 桶 → 被后台化过的会话完整历史仍泄漏。</li>
 * </ol>
 * 删掉 SessionService.delete 里的任一处调用 → 对应断言 RED。
 */
@DisplayName("[skill-listing-cc-align] SessionService.delete 注册表清理接线")
class SessionServiceDeleteRegistryCleanupTest {

    @AfterEach
    void tearDown() {
        SkillListingSentRegistry.reset();
        SessionStartSeenRegistry.reset();
    }

    private static SessionService newService(String sessionId) {
        SessionService service = new SessionService();
        SessionMapper sessionMapper = mock(SessionMapper.class);
        SessionRecord rec = new SessionRecord();
        rec.setId(sessionId);
        when(sessionMapper.selectOneById(sessionId)).thenReturn(rec);
        ReflectionTestUtils.setField(service, "sessionMapper", sessionMapper);
        ReflectionTestUtils.setField(service, "messageMapper", mock(MessageMapper.class));
        ReflectionTestUtils.setField(service, "sessionFileMapper", mock(SessionFileMapper.class));
        // chatService/wsTemplate/spawnInProcess/teamHelpers/... 保持 null → delete 内各 best-effort 段跳过
        return service;
    }

    @Test
    @DisplayName("delete → skill_listing 槽位回收（纯清理，不残留 CLEARED）")
    void delete_clearsSkillListingEntriesWithoutClearedResidue() {
        String id = "sess-" + UUID.randomUUID().toString().substring(0, 8);
        SessionService service = newService(id);

        // 该会话已 decided（主线程 + 子代理两槽）
        SkillListingSentRegistry.decide(id, "", List.of("commit"), false);
        SkillListingSentRegistry.decide(id, "sub-1", List.of("commit"), false);
        assertThat(SkillListingSentRegistry.isInitialized(id, "")).isTrue();

        service.delete(id);

        assertThat(SkillListingSentRegistry.isInitialized(id, ""))
            .as("删除会话必须回收主线程槽（防无界增长）；删掉 removeSessionEntries 调用即 RED").isFalse();
        assertThat(SkillListingSentRegistry.isInitialized(id, "sub-1"))
            .as("删除会话必须回收子代理槽").isFalse();
        // 未置 CLEARED：残留会让同一 key 的下一次 decide 走 /clear 分支整份重发（且永不被消费 → 无界增长）。
        assertThat(SkillListingSentRegistry.decide(id, "", List.of("commit"), true).names())
            .as("删除路径不得残留 CLEARED 类重发意图").isEmpty();
    }

    @Test
    @DisplayName("delete → SessionStartSeenRegistry 键回收（P2-11，防常驻 JVM 内键泄漏）")
    void delete_clearsSessionStartSeenKey() {
        String id = "sess-" + UUID.randomUUID().toString().substring(0, 8);
        SessionService service = newService(id);

        // 该会话本进程已跑过 SessionStart（冷启动判据落位）
        assertThat(SessionStartSeenRegistry.markSeen(id))
            .as("前置：首次 markSeen 必须为冷（true）").isTrue();
        assertThat(SessionStartSeenRegistry.markSeen(id))
            .as("前置：同进程第二次 markSeen 必须为热（false）—— 键已驻留").isFalse();

        service.delete(id);

        // WHY 该断言重要：键若不回收，长跑 JVM 下随「删过的会话数」无界累积（本表是进程级静态
        //   HashMap<String,Boolean>）；审计 P2-11 —— 本表此前全仓唯一移除点只有 /clear，
        //   会话删除路径独漏。CC 无对应动作（一进程一会话，会话结束即进程退出）。
        assertThat(SessionStartSeenRegistry.markSeen(id))
            .as("删除会话必须回收 SessionStart 判据键；删掉 SessionService.delete 里的 "
                + "SessionStartSeenRegistry.remove(id) 即 RED").isTrue();
    }

    @Test
    @DisplayName("delete → SessionAgentStateRegistry 双桶清理（sessions + 后台化 agents）")
    void delete_clearsBothAgentStateBuckets() {
        String id = "sess-" + UUID.randomUUID().toString().substring(0, 8);
        SessionService service = newService(id);

        SessionAgentStateRegistry registry = new SessionAgentStateRegistry();
        ReflectionTestUtils.setField(service, "sessionAgentStateRegistry", registry);

        AgentState mainState = new AgentState("sys", id, null);
        String bgAgentId = AgentContext.createAgentId();
        // 后台化主会话：MainSessionBackgroundService 以 agentId（a+16hex）注册（agents 桶），sessionId 相同。
        AgentState bgState = new AgentState("sys", id, bgAgentId);
        registry.register(id, mainState);
        registry.registerAgent(bgAgentId, bgState);
        assertThat(registry.size()).isEqualTo(2);

        service.delete(id);

        assertThat(registry.get(id))
            .as("sessions 桶主状态必须移除").isNull();
        assertThat(registry.getByAgentId(bgAgentId))
            .as("后台化主会话注册在 agents 桶（agentUuid 键）—— 只清 sessions 桶则本断言 RED（finding：只修了一半）")
            .isNull();
    }

    @Test
    @DisplayName("[T2] delete → LeaderPermissionBridge 本会话桶摘除（会话结束清理，注册/注销成对）")
    void delete_clearsLeaderPermissionBridgeSessionBucket() {
        // WHY（规则九）：LeaderPermissionBridge 自 [T2] 起按会话分桶（注册 = TeamCreateTool 建 team /
        //   注销 = TeamDeleteTool 解散）。**会话被删除**是「team 未被显式解散」的兜底路径
        //   （用户直接删会话）—— 若此处不摘桶：
        //   ① 常驻 JVM 里桶随「删过的会话数」无界增长；
        //   ② sessionId 复用/回归时取到上一世会话的确认表面，把权限弹窗推给错误会话（串台第二形态）。
        //   变异点：删掉 SessionService.delete 里的 LeaderPermissionBridge.clearSession(id) ⇒ RED。
        String id = "sess-" + UUID.randomUUID().toString().substring(0, 8);
        SessionService service = newService(id);

        LeaderPermissionBridge.SetToolUseConfirmQueueFn queueSetter = updater -> {
        };
        LeaderPermissionBridge.SetToolPermissionContextFn ctxSetter = (context, preserveMode) -> {
        };
        LeaderPermissionBridge.registerLeaderToolUseConfirmQueue(id, queueSetter);
        LeaderPermissionBridge.registerLeaderSetToolPermissionContext(id, ctxSetter);
        assertThat(LeaderPermissionBridge.getLeaderToolUseConfirmQueue(id)).isNotNull();

        service.delete(id);

        assertThat(LeaderPermissionBridge.getLeaderToolUseConfirmQueue(id))
            .as("删会话必须摘除本会话的队列 setter 桶（否则悬挂 + 复用串台）").isNull();
        assertThat(LeaderPermissionBridge.getLeaderSetToolPermissionContext(id))
            .as("删会话必须摘除本会话的权限上下文 setter 桶").isNull();
    }

    @Test
    @DisplayName("[Fix-Lifecycle] delete → 原子关闭并清理本会话 NotificationQueue / TeammateMailbox ledger / SendMessageTool hop50，不伤及会话 B")
    void delete_clearsOwnerNotificationQueueLedgerAndHopState_isolatedFromOtherSession() throws Exception {
        java.nio.file.Path tmp = java.nio.file.Files.createTempDirectory("sess-del-lifecycle");
        com.nexusai.application.agent.tasks.TaskSystemConfig.clearForTest();
        com.nexusai.application.agent.team.TeammateMailbox.resetLedgerForTest();
        System.setProperty("nexusai.task.config-dir", tmp.toString());
        System.setProperty("nexusai.experimental.agent-teams", "true");
        try {
            String sessA = "sess-" + UUID.randomUUID().toString().substring(0, 8);
            String sessB = "sess-" + UUID.randomUUID().toString().substring(0, 8);

            // 1) 为 A 与 B 写入 Mailbox ledger（通过真实 writeToMailboxReturningId）
            java.nio.file.Path teamA = tmp.resolve("teams").resolve("ta");
            java.nio.file.Path teamB = tmp.resolve("teams").resolve("tb");
            java.nio.file.Files.createDirectories(teamA);
            java.nio.file.Files.createDirectories(teamB);
            java.nio.file.Files.writeString(teamA.resolve("config.json"),
                "{\"name\":\"ta\",\"leadAgentId\":\"team-lead@ta\",\"leadSessionId\":\"" + sessA
                + "\",\"members\":[{\"agentId\":\"team-lead@ta\",\"name\":\"team-lead\",\"tmuxPaneId\":\"\"},"
                + "{\"agentId\":\"alice@ta\",\"name\":\"alice\",\"tmuxPaneId\":\"in-process\"}]}");
            java.nio.file.Files.writeString(teamB.resolve("config.json"),
                "{\"name\":\"tb\",\"leadAgentId\":\"team-lead@tb\",\"leadSessionId\":\"" + sessB
                + "\",\"members\":[{\"agentId\":\"team-lead@tb\",\"name\":\"team-lead\",\"tmuxPaneId\":\"\"},"
                + "{\"agentId\":\"alice@tb\",\"name\":\"alice\",\"tmuxPaneId\":\"in-process\"}]}");
            assertThat(com.nexusai.application.agent.team.TeammateMailbox.writeToMailboxReturningId(
                "alice", com.nexusai.application.agent.team.TeammateMailbox.TeammateMessage.of(
                    "team-lead", "hi-a", com.nexusai.application.agent.team.TeammateMailbox.isoNow(), null),
                "ta", sessA)).isPresent();
            assertThat(com.nexusai.application.agent.team.TeammateMailbox.writeToMailboxReturningId(
                "alice", com.nexusai.application.agent.team.TeammateMailbox.TeammateMessage.of(
                    "team-lead", "hi-b", com.nexusai.application.agent.team.TeammateMailbox.isoNow(), null),
                "tb", sessB)).isPresent();

            // 2) 为 A 与 B 累积 NotificationQueue 通知与 SendMessageTool hop50 计数
            com.nexusai.application.agent.tasks.NotificationQueue queue =
                new com.nexusai.application.agent.tasks.NotificationQueue();
            queue.tryEnqueuePendingNotification(
                com.nexusai.application.agent.tasks.NotificationQueue.createTrustedTeammateTerminatedItem(
                    sessA, "ta", "alice@ta", "alice", "alice A terminated"));
            queue.tryEnqueuePendingNotification(
                com.nexusai.application.agent.tasks.NotificationQueue.createTrustedTeammateTerminatedItem(
                    sessB, "tb", "alice@tb", "alice", "alice B terminated"));

            com.nexusai.application.agent.tool.impl.SendMessageTool sendTool =
                new com.nexusai.application.agent.tool.impl.SendMessageTool(
                    new com.nexusai.application.agent.team.TeamHelpers());
            Object guard = ReflectionTestUtils.getField(sendTool, "teammateHopGuard");
            for (int i = 0; i < 50; i++) {
                ReflectionTestUtils.invokeMethod(guard, "recordAndAdmit", sessA, "alice@ta", "bob@ta");
                ReflectionTestUtils.invokeMethod(guard, "recordAndAdmit", sessB, "alice@tb", "bob@tb");
            }
            assertThat((Boolean) ReflectionTestUtils.invokeMethod(guard, "recordAndAdmit", sessA, "alice@ta", "bob@ta")).isFalse();
            assertThat((Boolean) ReflectionTestUtils.invokeMethod(guard, "recordAndAdmit", sessB, "alice@tb", "bob@tb")).isFalse();

            // 执行 delete(sessA)
            SessionService service = newService(sessA);
            ReflectionTestUtils.setField(service, "notificationQueue", queue);
            ReflectionTestUtils.setField(service, "sendMessageTool", sendTool);
            service.delete(sessA);

            // 断言 A 全清理：NotificationQueue 关闭且空、ledger 遗忘（重新 classify 不再 VERIFIED）、hop50 重置
            assertThat(queue.isSessionClosedForTaskNotifications(sessA)).isTrue();
            assertThat(queue.drainForQuery(true, null, sessA)).isEmpty();
            List<com.nexusai.application.agent.team.TeammateMailbox.TeammateMessage> msgsA =
                com.nexusai.application.agent.team.TeammateMailbox.readUnreadMessages("alice", "ta");
            assertThat(com.nexusai.application.agent.team.TeammateMailbox.classifyProvenance(
                    msgsA, "alice", "ta", sessA, java.util.Set.of("alice")).get(msgsA.get(0)))
                .as("forgetSessionLedger 后 A 的账本必须已清")
                .isNotEqualTo(com.nexusai.application.agent.team.TeammateMailbox.Provenance.VERIFIED);
            assertThat((Boolean) ReflectionTestUtils.invokeMethod(guard, "recordAndAdmit", sessA, "alice@ta", "bob@ta"))
                .as("clearHopStateForSession 后 A 的 hop 计数必须已清")
                .isTrue();

            // 断言 B 丝毫未受影响
            assertThat(queue.isSessionClosedForTaskNotifications(sessB)).isFalse();
            assertThat(queue.drainForQuery(true, null, sessB)).hasSize(1);
            List<com.nexusai.application.agent.team.TeammateMailbox.TeammateMessage> msgsB =
                com.nexusai.application.agent.team.TeammateMailbox.readUnreadMessages("alice", "tb");
            assertThat(com.nexusai.application.agent.team.TeammateMailbox.classifyProvenance(
                    msgsB, "alice", "tb", sessB, java.util.Set.of("alice")).get(msgsB.get(0)))
                .as("B 的账本必须保持 VERIFIED")
                .isEqualTo(com.nexusai.application.agent.team.TeammateMailbox.Provenance.VERIFIED);
            assertThat((Boolean) ReflectionTestUtils.invokeMethod(guard, "recordAndAdmit", sessB, "alice@tb", "bob@tb"))
                .as("B 的 hop 计数不得被 A 的 delete 误清")
                .isFalse();
        } finally {
            com.nexusai.application.agent.team.TeammateMailbox.resetLedgerForTest();
            com.nexusai.application.agent.tasks.TaskSystemConfig.clearForTest();
            System.clearProperty("nexusai.task.config-dir");
        }
    }
}
