package com.nexusai.application.agent.subagent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 运行 Tab 历史子代理「状态/列表」一致性 · 纯单元测试（无 Spring / 无 DB / 无 Mockito）。
 *
 * <h2>锁死的缺陷</h2>
 * <ol>
 *   <li><b>状态</b>：{@link AgentTranscript#inferStatus} 原来只读末尾 8KB 并从中截行；
 *       当最后一条消息 JSON &gt; 8192B 时窗口内没有以 {@code &#123;} 起始的完整行 ⇒ 真实
 *       completed 被误判 unknown（现网 1221 条里 153 条）。本组用例要求「从文件末尾按有界
 *       分块向前定位最后一条完整可解析的有效记录」，且不改动现有 completed/failed/incomplete
 *       判据、不按正文里的「完成」字样判态、末记录损坏时保守 unknown。</li>
 *   <li><b>列表</b>：{@link AgentTranscript#listAgentIds} 原来只按文件名收 {@code agent-*.jsonl}；
 *       纯 {@code type=content-replacement} 文件（现网 31 条）也被当成子代理，点进详情必 404。
 *       本组用例要求排除「无任何消息记录」的文件，但<b>不得按 UUID 命名一律排除</b>，
 *       也不得吞掉 incomplete/failed 记录。</li>
 * </ol>
 *
 * <p>所有文件都写在 JUnit {@link TempDir} 下，绝不触碰用户真实会话目录。
 */
@DisplayName("[run-state] 子代理状态推断与历史列表一致性")
class AgentTranscriptRunStateConsistencyTest {

    private static final String SESS = "sess-runstate";
    private static final String HEX = "a0123456789abcdef";
    /** 现网真实出现过的一种「纯 content-replacement」文件名形态（UUID），必须靠内容而不是名字排除。 */
    private static final String UUID_AGENT = "27f331d8-4ada-ddb5-0000-000000000000";

    private static final ObjectMapper JSON = new ObjectMapper();

    @TempDir
    Path tmp;

    @BeforeEach
    @AfterEach
    void resetListCache() {
        AgentTranscript.clearListCache();
    }

    // ─────────────────────────── 状态推断 ───────────────────────────

    @Test
    @DisplayName("末条 assistant JSON > 8192B → completed（不是 unknown）")
    void longAssistantTailBeyond8kIsCompleted() throws Exception {
        String big = "A".repeat(9000);
        writeTranscript(HEX,
            message("user", "hi", false, HEX) + "\n"
                + message("assistant", big, false, HEX) + "\n");

        assertThat(AgentTranscript.inferStatus(tmp, SESS, HEX)).isEqualTo("completed");
    }

    @Test
    @DisplayName("末条失败 tool JSON > 8192B → failed（不因窗口截断退回 completed/unknown）")
    void longFailedToolTailStaysFailed() throws Exception {
        writeTranscript(HEX,
            message("assistant", "started", false, HEX) + "\n"
                + message("tool", "E".repeat(9000), true, HEX) + "\n");

        assertThat(AgentTranscript.inferStatus(tmp, SESS, HEX)).isEqualTo("failed");
    }

    @Test
    @DisplayName("末条非错误 tool JSON > 8192B → incomplete（原判据不变）")
    void longNonErrorToolTailIsIncomplete() throws Exception {
        writeTranscript(HEX,
            message("assistant", "started", false, HEX) + "\n"
                + message("tool", "T".repeat(9000), false, HEX) + "\n");

        assertThat(AgentTranscript.inferStatus(tmp, SESS, HEX)).isEqualTo("incomplete");
    }

    @Test
    @DisplayName("CRLF 行尾 + 末条 > 8192B → completed")
    void crlfWithLongTailIsCompleted() throws Exception {
        writeTranscript(HEX,
            message("user", "hi", false, HEX) + "\r\n"
                + message("assistant", "C".repeat(9000), false, HEX) + "\r\n");

        assertThat(AgentTranscript.inferStatus(tmp, SESS, HEX)).isEqualTo("completed");
    }

    @Test
    @DisplayName("中文多字节末条 > 16KB（跨分块边界）→ completed，解码不截断")
    void multibyteLongTailIsDecodedWhole() throws Exception {
        // 12000 个汉字 ≈ 36000 字节，尾部扫描的 16KB 分块边界必落在多字节字符中间。
        String big = "汉".repeat(12000);
        writeTranscript(HEX,
            message("user", "hi", false, HEX) + "\n"
                + message("assistant", big, false, HEX) + "\n");

        assertThat(AgentTranscript.inferStatus(tmp, SESS, HEX)).isEqualTo("completed");
    }

    @Test
    @DisplayName("文件无尾换行 → completed")
    void noTrailingNewlineIsCompleted() throws Exception {
        writeTranscript(HEX, message("assistant", "done", false, HEX));

        assertThat(AgentTranscript.inferStatus(tmp, SESS, HEX)).isEqualTo("completed");
    }

    @Test
    @DisplayName("末尾是 > 8KB 的截断坏行 → 回退上一条完整 assistant 记录 = completed")
    void truncatedLargeTailFallsBackToPreviousRecord() throws Exception {
        String truncated = "{\"role\":\"assistant\",\"content\":\"" + "x".repeat(9000);
        writeTranscript(HEX,
            message("assistant", "完整答复", false, HEX) + "\n" + truncated);

        assertThat(AgentTranscript.inferStatus(tmp, SESS, HEX)).isEqualTo("completed");
    }

    @Test
    @DisplayName("文件只有损坏/截断行（无有效记录）→ unknown（保守，不猜 completed）")
    void corruptOnlyFileIsUnknown() throws Exception {
        writeTranscript(HEX,
            "not a json line\n"
                + "{\"role\":\"assistant\",\"content\":\"cut\n"
                + "{\"role\":\"tool\",\"content\":\"also cut");

        assertThat(AgentTranscript.inferStatus(tmp, SESS, HEX)).isEqualTo("unknown");
    }

    @Test
    @DisplayName("末条 content-replacement（> 8KB）不是消息 → 跳过并取上一条 assistant = completed")
    void contentReplacementTailIsSkipped() throws Exception {
        writeTranscript(HEX,
            message("assistant", "done", false, HEX) + "\n"
                + contentReplacement(HEX, "R".repeat(9000)) + "\n");

        assertThat(AgentTranscript.inferStatus(tmp, SESS, HEX)).isEqualTo("completed");
    }

    @Test
    @DisplayName("正文出现「完成」字样不构成状态信号 → 末条 tool 仍判 incomplete")
    void textCompletedIsNotAStatusSignal() throws Exception {
        writeTranscript(HEX, message("tool", "完成", false, HEX) + "\n");

        assertThat(AgentTranscript.inferStatus(tmp, SESS, HEX)).isEqualTo("incomplete");
    }

    // ─────────────────────────── 历史列表 ───────────────────────────

    @Test
    @DisplayName("纯 content-replacement 文件不列入历史（即使文件名是 UUID）")
    void pureContentReplacementFileIsNotListed() throws Exception {
        writeTranscript(HEX, message("assistant", "done", false, HEX) + "\n");
        writeTranscript(UUID_AGENT, contentReplacement(UUID_AGENT, "replaced") + "\n");

        List<String> ids = AgentTranscript.listAgentIds(tmp, SESS, 0);

        assertThat(ids).containsExactly(HEX);
    }

    @Test
    @DisplayName("UUID 命名的真实子代理仍保留（不得按命名一律排除）")
    void uuidNamedRealAgentIsListed() throws Exception {
        writeTranscript(UUID_AGENT, message("assistant", "done", false, UUID_AGENT) + "\n");

        List<String> ids = AgentTranscript.listAgentIds(tmp, SESS, 0);

        assertThat(ids).containsExactly(UUID_AGENT);
    }

    @Test
    @DisplayName("content-replacement + 真实消息混合文件仍列入；failed/incomplete 记录不被吞")
    void mixedFileWithErrorRecordsIsListed() throws Exception {
        writeTranscript(HEX,
            contentReplacement(HEX, "replaced") + "\n"
                + message("user", "go", false, HEX) + "\n"
                + message("tool", "denied", true, HEX) + "\n");

        assertThat(AgentTranscript.listAgentIds(tmp, SESS, 0)).containsExactly(HEX);
        assertThat(AgentTranscript.inferStatus(tmp, SESS, HEX)).isEqualTo("failed");
    }

    @Test
    @DisplayName("缓存失效：新增真实子代理可见、新增纯 content-replacement 文件仍不可见")
    void cacheInvalidationCoversContentFilter() throws Exception {
        writeTranscript(HEX, message("assistant", "done", false, HEX) + "\n");
        assertThat(AgentTranscript.listAgentIds(tmp, SESS, 0)).containsExactly(HEX);

        // 目录 mtime 变化 = 缓存 key 变化（真实生产路径；测试里显式抬高毫秒避免同刻度）。
        String newHex = "a1111111111111111";
        writeTranscript(newHex, message("assistant", "done", false, newHex) + "\n");
        Files.setLastModifiedTime(subDir(), FileTime.fromMillis(System.currentTimeMillis() + 1_000L));
        assertThat(AgentTranscript.listAgentIds(tmp, SESS, 0))
            .containsExactlyInAnyOrder(HEX, newHex);

        // 纯 content-replacement 文件出现（同样换 key）→ 仍然不列。
        writeTranscript(UUID_AGENT, contentReplacement(UUID_AGENT, "replaced") + "\n");
        Files.setLastModifiedTime(subDir(), FileTime.fromMillis(System.currentTimeMillis() + 2_000L));
        assertThat(AgentTranscript.listAgentIds(tmp, SESS, 0))
            .containsExactlyInAnyOrder(HEX, newHex);

        // 显式清缓存后结论不变。
        AgentTranscript.clearListCache();
        assertThat(AgentTranscript.listAgentIds(tmp, SESS, 0))
            .containsExactlyInAnyOrder(HEX, newHex);
    }

    // ─────────────────────────── helpers ───────────────────────────

    private Path subDir() throws IOException {
        return Files.createDirectories(tmp.resolve(SESS).resolve("subagents"));
    }

    private void writeTranscript(String agentId, String content) throws IOException {
        Files.writeString(subDir().resolve("agent-" + agentId + ".jsonl"),
            content, StandardCharsets.UTF_8);
    }

    private static String message(String role, String content, boolean isError, String agentId)
            throws Exception {
        ObjectNode n = JSON.createObjectNode();
        n.put("uuid", UUID.randomUUID().toString());
        n.put("role", role);
        if (content != null) {
            n.put("content", content);
        }
        if (isError) {
            n.put("isError", true);
        }
        n.put("agentId", agentId);
        n.put("isSidechain", true);
        n.put("timestamp", "2026-12-08T10:00:00Z");
        return JSON.writeValueAsString(n);
    }

    private static String contentReplacement(String agentId, String replacement) throws Exception {
        ObjectNode n = JSON.createObjectNode();
        n.put("type", "content-replacement");
        n.put("sessionId", SESS);
        n.put("agentId", agentId);
        ArrayNode replacements = n.putArray("replacements");
        ObjectNode rec = replacements.addObject();
        rec.put("toolUseId", "toolu_" + UUID.randomUUID());
        rec.put("replacement", replacement);
        return JSON.writeValueAsString(n);
    }
}