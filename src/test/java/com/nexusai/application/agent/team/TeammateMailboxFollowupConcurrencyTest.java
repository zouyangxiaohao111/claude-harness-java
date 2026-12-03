package com.nexusai.application.agent.team;

import com.nexusai.application.agent.tasks.TaskSystemConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Fix-Mailbox-Followup D4 确定性并发线性化测试（Latch/Barrier 严格编排，非随机多跑）：
 * <ul>
 *   <li>同 owner {@code forget(pathA)} 后 {@code record(pathB)} 可见性；</li>
 *   <li>同 owner {@code record(pathB)} 后 {@code forget(pathB)} 清空与 {@code forget(pathA)} 保留；</li>
 *   <li>同 owner {@code forget(pathA)} 与 {@code record(pathB)} 交叠可线性化（杜绝旧 SessionLedger 脱 map 后写入丢失）；</li>
 *   <li>跨 owner（Session A vs Session B）不全局串行：Session A 持锁期间 Session B 独立完成写账本。</li>
 * </ul>
 */
@DisplayName("Fix-Mailbox-Followup D4 · Ledger owner 粒度线性化确定性并发验证")
class TeammateMailboxFollowupConcurrencyTest {

    private static final String TEAM_A = "conc-team-a";
    private static final String SESS_A = "sess-conc-alpha-01";
    private static final String SESS_B = "sess-conc-beta-99";

    @TempDir
    Path tempDir;

    @BeforeEach
    void setUp() {
        TeammateMailbox.beforeForgetEmptyReturnForTest = null;
        TeammateMailbox.resetLedgerForTest();
        System.setProperty("nexusai.task.config-dir", tempDir.toString());
        System.setProperty("nexusai.experimental.agent-teams", "true");
    }

    @AfterEach
    void tearDown() {
        TeammateMailbox.beforeForgetEmptyReturnForTest = null;
        TeammateMailbox.resetLedgerForTest();
        TaskSystemConfig.clearForTest();
        System.clearProperty("nexusai.task.config-dir");
        System.clearProperty("nexusai.experimental.agent-teams");
    }

    private static TeammateMailbox.TeammateMessage v1Msg(String from, String text) {
        return new TeammateMailbox.TeammateMessage(
            "message", from, text, "2026-12-02T00:00:00.000Z", false,
            1, UUID.randomUUID().toString(), null, null, null, null);
    }

    private void writeTeamConfig(String team, String leadSessionId) throws Exception {
        Path teamDir = tempDir.resolve("teams").resolve(TeamHelpers.sanitizeName(team));
        Files.createDirectories(teamDir);
        String cfg = "{\"name\":\"" + team + "\",\"leadAgentId\":\"team-lead@" + team
            + "\",\"leadSessionId\":\"" + leadSessionId + "\",\"members\":["
            + "{\"agentId\":\"team-lead@" + team + "\",\"name\":\"team-lead\",\"tmuxPaneId\":\"leader\"},"
            + "{\"agentId\":\"a@" + team + "\",\"name\":\"a\",\"tmuxPaneId\":\"in-process\"},"
            + "{\"agentId\":\"b@" + team + "\",\"name\":\"b\",\"tmuxPaneId\":\"in-process\"}]}";
        Files.writeString(teamDir.resolve("config.json"), cfg);
    }

    @Test
    @DisplayName("D4-1: 确定性顺序 forget(pathA) 后 record(pathB) 必可见，record 后 forget(samePath) 必清空")
    void deterministicOrdering_forgetThenRecord_andRecordThenForget() throws Exception {
        Path pathA = TeammateMailbox.getInboxPath("a", TEAM_A);
        Path pathB = TeammateMailbox.getInboxPath("b", TEAM_A);
        TeammateMailbox.TeammateMessage msgA = v1Msg("team-lead", "msg-a");
        TeammateMailbox.TeammateMessage msgB = v1Msg("team-lead", "msg-b");

        TeammateMailbox.recordLedgerForTest(SESS_A, pathA, msgA);
        assertTrue(TeammateMailbox.ledgerWroteForTest(SESS_A, pathA, msgA));

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            // (1) forget(pathA) -> latch -> record(pathB)
            CountDownLatch forgetDone = new CountDownLatch(1);
            Future<?> f1 = pool.submit(() -> {
                TeammateMailbox.forgetLedgerForTest(SESS_A, pathA);
                forgetDone.countDown();
            });
            Future<?> f2 = pool.submit(() -> {
                try {
                    assertTrue(forgetDone.await(5, TimeUnit.SECONDS));
                    TeammateMailbox.recordLedgerForTest(SESS_A, pathB, msgB);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new RuntimeException(e);
                }
            });
            f1.get(5, TimeUnit.SECONDS);
            f2.get(5, TimeUnit.SECONDS);

            assertFalse(TeammateMailbox.ledgerWroteForTest(SESS_A, pathA, msgA), "pathA 已被 forget");
            assertTrue(TeammateMailbox.ledgerWroteForTest(SESS_A, pathB, msgB), "forget(pathA) 后 record(pathB) 必可见");

            // (2) record(pathB) -> latch -> forget(pathB) 清空整桶
            CountDownLatch recordDone = new CountDownLatch(1);
            TeammateMailbox.TeammateMessage msgB2 = v1Msg("team-lead", "msg-b2");
            Future<?> f3 = pool.submit(() -> {
                TeammateMailbox.recordLedgerForTest(SESS_A, pathB, msgB2);
                recordDone.countDown();
            });
            Future<?> f4 = pool.submit(() -> {
                try {
                    assertTrue(recordDone.await(5, TimeUnit.SECONDS));
                    TeammateMailbox.forgetLedgerForTest(SESS_A, pathB);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new RuntimeException(e);
                }
            });
            f3.get(5, TimeUnit.SECONDS);
            f4.get(5, TimeUnit.SECONDS);

            assertFalse(TeammateMailbox.ledgerWroteForTest(SESS_A, pathB, msgB2), "record 后 forget 同路径必须清空");
            assertFalse(TeammateMailbox.hasSessionLedgerForTest(SESS_A), "空桶必须从 sessions 移除释放内存");
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("D4-2: 同 owner 交叠 forget(pathA) vs record(pathB) 严格线性化（杜绝旧 SessionLedger 脱 map 后写入丢失）")
    void deterministicOverlap_sameOwnerForgetAndRecord_linearizableNoDetachedBucketLoss() throws Exception {
        writeTeamConfig(TEAM_A, SESS_A);

        // 先通过真实业务写盘为 mailbox "a" 登记账本（此时 SESS_A 桶仅含 pathA）
        assertTrue(TeammateMailbox.writeToMailboxReturningId(
            "a", TeammateMailbox.TeammateMessage.of("team-lead", "seed-a", TeammateMailbox.isoNow(), null),
            TEAM_A, SESS_A).isPresent());

        CountDownLatch forgetReachedRemoveBoundary = new CountDownLatch(1);
        CountDownLatch recordCompleted = new CountDownLatch(1);
        AtomicBoolean recordInterleavedBeforeForgetReturned = new AtomicBoolean(false);

        // 在 forget 判定桶为空、准备移除前注入确定性会合点：
        // - 修复后（computeIfPresent 持有同 owner bin 锁）：并发 record(SESS_A, pathB) 必须等待 forget 完成，
        //   等待 150ms 后 forget 返回 null 释放桶，随后 record 在新桶落账 → 绝不丢失！
        // - 若退回“锁外 sessions.remove”缺陷：并发 record 会在 sessions.remove 前抢写进旧对象并立刻触发 recordCompleted，
        //   随后 forget 执行 sessions.remove(SESS_A, oldSession) 把刚写入的 pathB 整桶抹丢 → 下方 VERIFIED 断言必红！
        TeammateMailbox.beforeForgetEmptyReturnForTest = () -> {
            forgetReachedRemoveBoundary.countDown();
            try {
                if (recordCompleted.await(150, TimeUnit.MILLISECONDS)) {
                    recordInterleavedBeforeForgetReturned.set(true);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<Boolean> fClearA = pool.submit(() -> TeammateMailbox.clearMailbox("a", TEAM_A, SESS_A));
            assertTrue(forgetReachedRemoveBoundary.await(5, TimeUnit.SECONDS),
                "clearMailbox(a) 必须进入 forget 空桶移除边界");

            Future<Optional<String>> fWriteB = pool.submit(() -> {
                Optional<String> id = TeammateMailbox.writeToMailboxReturningId(
                    "b", TeammateMailbox.TeammateMessage.of("team-lead", "concurrent-b", TeammateMailbox.isoNow(), null),
                    TEAM_A, SESS_A);
                recordCompleted.countDown();
                return id;
            });

            assertTrue(fClearA.get(5, TimeUnit.SECONDS), "clearMailbox(a) 必须成功");
            Optional<String> idB = fWriteB.get(5, TimeUnit.SECONDS);
            assertTrue(idB.isPresent(), "并发 writeToMailbox(b) 必须成功");

            assertFalse(recordInterleavedBeforeForgetReturned.get(),
                "同 owner 下 record 不得在 forget 空桶移除前写入即将脱离 map 的旧对象");

            List<TeammateMailbox.TeammateMessage> unreadB = TeammateMailbox.readUnreadMessages("b", TEAM_A);
            assertEquals(1, unreadB.size());
            assertEquals(TeammateMailbox.Provenance.VERIFIED,
                TeammateMailbox.classifyProvenance(unreadB, "b", TEAM_A, SESS_A, Set.of("a", "b")).get(unreadB.get(0)),
                "同 owner 并发 clearMailbox(a) 绝不得导致刚写入的 b 账本丢失而误判 FORGED");
        } finally {
            TeammateMailbox.beforeForgetEmptyReturnForTest = null;
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("D4-3: 不同 owner 会话不全局串行（Session A 停在 forget 临界区内时 Session B 独立完成 record）")
    void differentOwners_doNotGloballySerialize() throws Exception {
        Path pathA = TeammateMailbox.getInboxPath("a", TEAM_A);
        Path pathB = TeammateMailbox.getInboxPath("b", "conc-team-b");
        TeammateMailbox.TeammateMessage msgA = v1Msg("team-lead", "owner-a-msg");
        TeammateMailbox.TeammateMessage msgB = v1Msg("team-lead", "owner-b-msg");

        // 选用 ConcurrentHashMap 中不同桶位的两个 owner key，验证无全局锁串行
        String ownerA = SESS_A;
        String ownerB = SESS_B;
        TeammateMailbox.recordLedgerForTest(ownerA, pathA, msgA);

        CountDownLatch ownerAInForget = new CountDownLatch(1);
        CountDownLatch releaseOwnerA = new CountDownLatch(1);
        TeammateMailbox.beforeForgetEmptyReturnForTest = () -> {
            ownerAInForget.countDown();
            try {
                releaseOwnerA.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<?> fForgetA = pool.submit(() -> TeammateMailbox.forgetLedgerForTest(ownerA, pathA));
            assertTrue(ownerAInForget.await(5, TimeUnit.SECONDS), "Session A 应进入 forget 临界区");

            // Session A 尚未释放其 owner 锁，Session B 必须能够独立并发完成 record（不全局串行）
            Future<?> fRecordB = pool.submit(() -> TeammateMailbox.recordLedgerForTest(ownerB, pathB, msgB));
            assertDoesNotThrow(() -> fRecordB.get(2, TimeUnit.SECONDS),
                "Session B 在 Session A 持有 owner 锁期间必须独立完成，不得被全局锁阻塞");

            releaseOwnerA.countDown();
            fForgetA.get(5, TimeUnit.SECONDS);

            assertFalse(TeammateMailbox.ledgerWroteForTest(ownerA, pathA, msgA));
            assertTrue(TeammateMailbox.ledgerWroteForTest(ownerB, pathB, msgB));
        } finally {
            releaseOwnerA.countDown();
            TeammateMailbox.beforeForgetEmptyReturnForTest = null;
            pool.shutdownNow();
        }
    }
}
