package com.nexusai.application.agent.subagent.external;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nexusai.application.agent.subagent.AgentDefinition;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * claude stdin 常驻（真 mid-turn）的协议级回归。
 *
 * <p>WHY（真正的缺陷面）：这些测试锁的是「能不能把消息写进一个<b>已经活着</b>的进程，
 * 并且知道它这一轮答完了」。历史上这类功能最常见的失败是：
 * <ul>
 *   <li>帧形状不对 ⇒ CLI 打 {@code Error parsing streaming input line} 然后什么都不答；</li>
 *   <li>拿「进程退出」当 turn 结束 ⇒ 常驻进程永不退出，调用方永远等；</li>
 *   <li>为 claude 改常驻时顺手把 codex/agy/opencode 也改成常驻 ⇒ 它们挂住等 stdin。</li>
 * </ul>
 * 真机协议已于 2026-11-28 用 claude 2.1.332 两轮验证（第二轮答出第一轮暗号）。
 */
@DisplayName("[external-agent] claude stdin 常驻协议")
class ExternalCliStdinTurnTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    @DisplayName("user 帧形状固定：type=user / message.role=user / content[0]=text")
    void userFrameShape() throws Exception {
        String frame = ExternalAgentRunner.buildUserFrame("你好");
        JsonNode node = JSON.readTree(frame);

        assertThat(node.path("type").asText()).isEqualTo("user");
        assertThat(node.path("message").path("role").asText()).isEqualTo("user");
        JsonNode content = node.path("message").path("content");
        assertThat(content.isArray()).isTrue();
        assertThat(content).hasSize(1);
        assertThat(content.get(0).path("type").asText()).isEqualTo("text");
        assertThat(content.get(0).path("text").asText()).isEqualTo("你好");
    }

    @Test
    @DisplayName("帧必须是单行 JSON（含引号/换行/反斜杠也必须转义，不能断行）")
    void userFrameIsSingleEscapedLine() throws Exception {
        String text = "line1\nline2 \"quoted\" \\ back";
        String frame = ExternalAgentRunner.buildUserFrame(text);

        assertThat(frame).doesNotContain("\n");
        // 解析回来必须无损
        assertThat(JSON.readTree(frame).path("message").path("content").get(0)
                .path("text").asText()).isEqualTo(text);
    }

    @Test
    @DisplayName("turn 结束判定 = claude result 事件（不是进程退出）")
    void turnCompletesOnResultEvent() {
        ExternalStreamParser.Accumulator acc =
                ExternalStreamParser.accumulator("claude-stream-json");

        acc.acceptLine("{\"type\":\"system\",\"subtype\":\"init\",\"session_id\":\"s-1\"}");
        acc.acceptLine("{\"type\":\"assistant\",\"message\":{\"content\":"
                + "[{\"type\":\"text\",\"text\":\"收到\"}]}}");
        assertThat(acc.isTurnComplete()).as("assistant 事件还不是终态").isFalse();

        acc.acceptLine("{\"type\":\"result\",\"subtype\":\"success\",\"result\":\"收到\","
                + "\"session_id\":\"s-1\"}");
        assertThat(acc.isTurnComplete()).isTrue();

        ExternalStreamParser.Parsed parsed = acc.freeze();
        assertThat(parsed.text()).isEqualTo("收到");
        assertThat(parsed.sessionId()).isEqualTo("s-1");
    }

    @Test
    @DisplayName("两轮各自一个累积器：第二轮正文不会被第一轮污染（常驻轮换语义）")
    void turnsAreIndependent() {
        ExternalStreamParser.Accumulator turn1 =
                ExternalStreamParser.accumulator("claude-stream-json");
        turn1.acceptLine("{\"type\":\"assistant\",\"message\":{\"content\":"
                + "[{\"type\":\"text\",\"text\":\"收到\"}]}}");
        turn1.acceptLine("{\"type\":\"result\",\"result\":\"收到\"}");
        assertThat(turn1.freeze().text()).isEqualTo("收到");

        ExternalStreamParser.Accumulator turn2 =
                ExternalStreamParser.accumulator("claude-stream-json");
        turn2.acceptLine("{\"type\":\"assistant\",\"message\":{\"content\":"
                + "[{\"type\":\"text\",\"text\":\"蓝鲸\"}]}}");
        turn2.acceptLine("{\"type\":\"result\",\"result\":\"蓝鲸\"}");
        assertThat(turn2.isTurnComplete()).isTrue();
        assertThat(turn2.freeze().text()).isEqualTo("蓝鲸");
    }

    @Test
    @DisplayName("只有 claude（无手写 argv）走 stdin 常驻；codex/agy/opencode/pi 全部走原一次性路径")
    void onlyClaudeUsesPersistentStdin() {
        var claudeDef = minimal("claude-external", "claude");
        assertThat(ExternalAgentRunner.usePersistentStdin(
                ExternalRuntimeCatalog.find("claude"), claudeDef)).isTrue();

        for (String rt : List.of("codex", "agy", "opencode", "pi")) {
            assertThat(ExternalAgentRunner.usePersistentStdin(
                    ExternalRuntimeCatalog.find(rt), minimal(rt + "-external", rt)))
                    .as("runtime=%s 必须保持一次性 spawn", rt)
                    .isFalse();
        }
    }

    @Test
    @DisplayName("claude 手写 args（含 {prompt}）⇒ 尊重作者，不走常驻")
    void explicitClaudeArgsDisablePersistentStdin() {
        var def = AgentDefinition.ExternalAgentDefinition.builder(
                        "custom-claude", "desc", "userSettings", "")
                .runtime("claude")
                .args(List.of("--my-flag", "{prompt}"))
                .build();

        assertThat(ExternalAgentRunner.usePersistentStdin(
                ExternalRuntimeCatalog.find("claude"), def)).isFalse();
    }

    @Test
    @DisplayName("claude 的 argv 带 --input-format stream-json，且不再把 prompt 塞进 argv")
    void claudeArgvUsesStdinInputFormat() {
        var spec = ExternalRuntimeSpec.of(minimal("claude-external", "claude"), null, null);

        assertThat(spec.argv()).contains("--input-format", "stream-json");
        assertThat(spec.argv()).contains("--output-format", "stream-json");
        assertThat(spec.argv()).noneMatch(a -> a.contains("{prompt}"));
    }

    private static AgentDefinition.ExternalAgentDefinition minimal(String type, String runtime) {
        return AgentDefinition.ExternalAgentDefinition.builder(type, "desc", "userSettings", "")
                .runtime(runtime)
                .build();
    }
}