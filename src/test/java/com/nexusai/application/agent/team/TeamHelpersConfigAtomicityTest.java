package com.nexusai.application.agent.team;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.nexusai.application.agent.tasks.TaskSystemConfig;
import com.nexusai.infra.util.AtomicFileWriter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.MockedStatic;
import org.mockito.Mockito;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;

/**
 * team config.json 原子发布契约 · 生产缺陷回归（真实读者 + 真实并发）。
 *
 * <p>WHY（不是只修测试）：旧 {@code TeamHelpers.writeConfig} 用 {@code Files.writeString}
 * （TRUNCATE_EXISTING 直写），先截断再写，未持锁的读者（teamExists/readConfig/leadSessionId/
 * listMemberNames，含 SendMessageTool Gate3）可在此期间读到空/半截 JSON，被误判为「team 不存在
 * / no_team_context」。本测试要求：读者只能看到「旧完整版」或「新完整版」，永不空/半截/丢
 * leadSessionId/丢 members。
 *
 * <p>边界：只验证「单次读取返回的字节是完整版本」。不要求跨多次不同读取（readConfig 与
 * listMemberNames 各读一次文件）看到同一版本 —— 那是线性化，不是本修承诺；读者读到旧版本
 * 是允许的。
 *
 * <p>夹具隔离：{@code @TempDir} + {@code nexusai.task.config-dir} sysprop；先
 * {@link TaskSystemConfig#clearForTest()} 再设置 sysprop（clearForTest 会清同名 sysprop，
 * 顺序反了会落回真实 home 目录）。
 */
@DisplayName("TeamHelpers.config 原子发布 · 并发读者只见完整 JSON / 写失败可感知")
class TeamHelpersConfigAtomicityTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final String TEAM = "atomic-team";
    private static final String TEAM_LEAD = "team-lead";
    private static final String ALICE = "alice";
    private static final String BOB = "bob";
    private static final String LEAD_AGENT = "lead@atomic-team";
    private static final String LEAD_SESSION = "sess-atomic";

    /** 放大旧截断窗口：1200 成员 ≈ 150KB。 */
    private static final int MEMBER_COUNT = 1200;
    /** 1 writer × 200 次交替写。 */
    private static final int WRITE_CYCLES = 200;
    private static final long READER_BUDGET_NANOS = TimeUnit.SECONDS.toNanos(30);

    @TempDir
    Path tempDir;

    private String originalConfigDir;
    private TeamHelpers helpers;
    private Thread activeWriter;

    @BeforeEach
    void setUp() {
        originalConfigDir = System.getProperty("nexusai.task.config-dir");
        // clearForTest 会清 nexusai.task.config-dir ⇒ 必须先清、后设，否则夹具落到真实 home。
        TaskSystemConfig.clearForTest();
        System.setProperty("nexusai.task.config-dir", tempDir.toString());
        helpers = new TeamHelpers();
    }

    @AfterEach
    void tearDown() throws Exception {
        if (activeWriter != null) {
            activeWriter.interrupt();
            activeWriter.join(5_000);
            activeWriter = null;
        }
        // 先清测试期全局标志（含 config-dir），再恢复进入本测试前的真实值。
        TaskSystemConfig.clearForTest();
        if (originalConfigDir == null) {
            System.clearProperty("nexusai.task.config-dir");
        } else {
            System.setProperty("nexusai.task.config-dir", originalConfigDir);
        }
    }

    @Test
    @DisplayName("1 writer × 200 交替写 / 真实读者并发：永不读到空或半截 config.json")
    void concurrentReaders_neverObserveEmptyOrPartialConfig() throws Exception {
        String jsonA = buildConfig("variant-A", MEMBER_COUNT);
        String jsonB = buildConfig("variant-B", MEMBER_COUNT);
        helpers.writeConfig(TEAM, jsonA);
        assertThat(helpers.readConfig(TEAM)).isEqualTo(jsonA);

        Set<String> expectedNames = expectedMemberNames(MEMBER_COUNT);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        CountDownLatch writerDone = new CountDownLatch(1);
        // 双方在屏障后同时开始，保证读写真正交叠，而不是 writer 跑完再读。
        CyclicBarrier startBarrier = new CyclicBarrier(2);

        Thread writer = new Thread(() -> {
            try {
                startBarrier.await(10, TimeUnit.SECONDS);
                for (int i = 0; i < WRITE_CYCLES; i++) {
                    helpers.writeConfig(TEAM, (i & 1) == 0 ? jsonA : jsonB);
                }
            } catch (Throwable t) {
                failure.compareAndSet(null, t);
            } finally {
                writerDone.countDown();
            }
        }, "team-config-atomic-writer");
        writer.setDaemon(true);
        activeWriter = writer;
        writer.start();

        long deadline = System.nanoTime() + READER_BUDGET_NANOS;
        int reads = 0;
        try {
            startBarrier.await(10, TimeUnit.SECONDS);
            while (writerDone.getCount() > 0 && System.nanoTime() < deadline) {
                reads++;
                try {
                    verifyCompleteSnapshot(reads, expectedNames);
                } catch (AssertionError e) {
                    failure.compareAndSet(null, e);
                    break;
                }
                Thread.yield();
            }
        } finally {
            if (!writerDone.await(10, TimeUnit.SECONDS)) {
                writer.interrupt();
                writerDone.await(5, TimeUnit.SECONDS);
            }
            activeWriter = null;
        }

        assertThat(failure.get()).as("writer/reader 异常或读者读到空/半截 JSON").isNull();
        assertThat(writerDone.getCount()).as("writer 未在 30s 预算内完成 %s 次写", WRITE_CYCLES).isZero();
        assertThat(reads).as("读者至少应完成一次完整的四方法读取").isPositive();
        assertNoTempResidue(TEAM);
    }

    @Test
    @DisplayName("原子替换失败可感知：writeConfig 抛 UncheckedIOException，旧字节不变、无 temp")
    void atomicWriteFailure_isPerceivable_andLeavesOldConfigUntouched() throws Exception {
        String jsonA = buildConfig("variant-A", MEMBER_COUNT);
        String jsonB = buildConfig("variant-B", MEMBER_COUNT);
        helpers.writeConfig(TEAM, jsonA);
        Path config = helpers.configPath(TEAM);
        byte[] before = Files.readAllBytes(config);

        try (MockedStatic<AtomicFileWriter> mocked = Mockito.mockStatic(AtomicFileWriter.class)) {
            mocked.when(() -> AtomicFileWriter.writeUtf8(any(Path.class), anyString()))
                    .thenThrow(new IOException("simulated"));

            assertThatThrownBy(() -> helpers.writeConfig(TEAM, jsonB))
                    .as("直接写失败必须可感知（void 不得静默吞掉）")
                    .isInstanceOf(UncheckedIOException.class)
                    .hasMessageContaining("写入 team 配置文件失败")
                    .hasCauseInstanceOf(IOException.class);

            boolean updated = helpers.setMemberMode(TEAM, ALICE, "plan");
            assertThat(updated).as("withConfigLock 捕获写失败应返回 false").isFalse();
        }

        assertThat(Files.readAllBytes(config)).as("旧 config 字节不得被改动").isEqualTo(before);
        assertThat(helpers.readConfig(TEAM)).isEqualTo(jsonA);
        assertNoTempResidue(TEAM);
    }

    @Test
    @DisplayName("writeConfig 创建父目录并按 UTF-8 精确保留文本、无 temp 残留")
    void writeConfig_createsParentAndPreservesExactText() throws Exception {
        String team = "exact-text-team";
        Path config = helpers.configPath(team);
        assertThat(Files.exists(config.getParent())).as("前置：父目录尚不存在").isFalse();

        String json = buildConfig("variant-A", 3);
        helpers.writeConfig(team, json);

        assertThat(Files.isDirectory(config.getParent())).isTrue();
        assertThat(Files.readString(config, StandardCharsets.UTF_8)).isEqualTo(json);
        assertThat(helpers.readConfig(team)).isEqualTo(json);
        assertNoTempResidue(team);
    }

    // ─────────────────────────── helpers ───────────────────────────

    private void verifyCompleteSnapshot(int readNo, Set<String> expectedNames) {
        String where = "read#" + readNo;
        if (!helpers.teamExists(TEAM)) {
            throw new AssertionError(where + ": teamExists=false（config.json 不可见）");
        }
        String raw = helpers.readConfig(TEAM);
        if (raw == null || raw.isBlank()) {
            throw new AssertionError(where + ": readConfig 为空/null（截断窗口）");
        }
        JsonNode root;
        try {
            root = MAPPER.readTree(raw);
        } catch (Exception e) {
            throw new AssertionError(where + ": config.json 空/半截/非法 JSON, snippet=" + snippet(raw), e);
        }
        if (root == null || !root.isObject()) {
            throw new AssertionError(where + ": config.json 不是 JSON 对象, snippet=" + snippet(raw));
        }
        String lead = root.path("leadSessionId").asText(null);
        if (!LEAD_SESSION.equals(lead)) {
            throw new AssertionError(where + ": 丢 leadSessionId（实际=" + lead + "）, snippet=" + snippet(raw));
        }
        JsonNode members = root.get("members");
        if (members == null || !members.isArray()) {
            throw new AssertionError(where + ": 丢 members 数组, snippet=" + snippet(raw));
        }
        if (members.size() != MEMBER_COUNT) {
            throw new AssertionError(where + ": members 数量=" + members.size() + "，期望 " + MEMBER_COUNT
                    + "（半截/丢成员）");
        }

        String leadSession = helpers.leadSessionId(TEAM);
        if (!LEAD_SESSION.equals(leadSession)) {
            throw new AssertionError(where + ": leadSessionId(TEAM)=" + leadSession + "（期望 " + LEAD_SESSION + "）");
        }

        Set<String> actualNames = new LinkedHashSet<>(helpers.listMemberNames(TEAM));
        if (!actualNames.equals(expectedNames)) {
            throw new AssertionError(where + ": listMemberNames 成员集不符 size=" + actualNames.size()
                    + "，missing=" + missing(expectedNames, actualNames));
        }
    }

    private static Set<String> missing(Set<String> expected, Set<String> actual) {
        return expected.stream().filter(n -> !actual.contains(n)).limit(5).collect(Collectors.toSet());
    }

    private static String snippet(String raw) {
        if (raw == null) {
            return "<null>";
        }
        return raw.length() <= 240 ? raw : raw.substring(0, 240) + "...";
    }

    private void assertNoTempResidue(String team) throws IOException {
        Path dir = helpers.teamDir(team);
        if (!Files.isDirectory(dir)) {
            return;
        }
        try (Stream<Path> entries = Files.list(dir)) {
            List<String> temps = entries
                    .map(p -> p.getFileName().toString())
                    .filter(n -> n.startsWith(".tmp."))
                    .collect(Collectors.toList());
            assertThat(temps).as("AtomicFileWriter 临时文件残留").isEmpty();
        }
    }

    private static Set<String> expectedMemberNames(int count) {
        Set<String> names = new LinkedHashSet<>();
        names.add(TEAM_LEAD);
        names.add(ALICE);
        names.add(BOB);
        for (int i = 3; i < count; i++) {
            names.add(memberName(i));
        }
        return names;
    }

    private static String memberName(int index) {
        if (index == 0) {
            return TEAM_LEAD;
        }
        if (index == 1) {
            return ALICE;
        }
        if (index == 2) {
            return BOB;
        }
        return String.format("member-%04d", index);
    }

    /**
     * 构造完整合法 config.json。A/B 仅在 {@code description} 不同；leadSessionId 与成员 name
     * 集合恒相同，故读者无论命中旧版还是新版都必须通过断言。
     */
    private static String buildConfig(String description, int memberCount) {
        ObjectNode root = MAPPER.createObjectNode();
        root.put("name", TEAM);
        root.put("createdAt", "2026-12-03T00:00:00Z");
        root.put("leadAgentId", LEAD_AGENT);
        root.put("leadSessionId", LEAD_SESSION);
        root.put("description", description);
        ArrayNode members = root.putArray("members");
        for (int i = 0; i < memberCount; i++) {
            String name = memberName(i);
            ObjectNode member = members.addObject();
            member.put("agentId", name + "@" + TEAM);
            member.put("name", name);
            member.put("joinedAt", 1_700_000_000_000L + i);
            member.put("tmuxPaneId", "pane-" + i);
            member.putArray("subscriptions").add("all");
        }
        return root.toString();
    }
}
