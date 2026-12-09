package com.nexusai.application.agent.tool.impl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.mybatisflex.core.query.QueryWrapper;
import com.nexusai.application.agent.AgentState;
import com.nexusai.application.agent.SessionAgentStateRegistry;
import com.nexusai.application.agent.permission.PermissionMode;
import com.nexusai.application.agent.skill.NexusaiPaths;
import com.nexusai.application.agent.tool.AbortController;
import com.nexusai.application.agent.tool.ToolResult;
import com.nexusai.application.agent.tool.ToolUseBlock;
import com.nexusai.application.agent.tool.ToolUseContext;
import com.nexusai.application.session.SessionArtifactService;
import com.nexusai.repository.session.entity.SessionArtifactRecord;
import com.nexusai.repository.session.mapper.SessionArtifactMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * ArtifactTool（本地版）意图测试 · 发布即登记（2026-12-08 用户裁定「直接引导调用发布，精准拿 id」）。
 *
 * <p>纯 JUnit：真实 {@link SessionArtifactService} + mock {@link SessionArtifactMapper}（⛔ 不连真库、
 * ⛔ 不 @SpringBootTest）。覆盖：首发布返回真实 id、同入口重发同 id 且 created=false、
 * 合法子目录登记、同名不同子目录不误覆盖、登记失败不伪装成功、路径越界拒绝、构造/service 缺失。
 */
@DisplayName("Artifact · 发布即登记（id/created/子目录/失败/越界）")
class ArtifactToolTest {

    private static final String SESSION = "sess-artifact-tool";
    private static final ObjectMapper JSON = new ObjectMapper();

    @TempDir
    Path tmp;

    private SessionArtifactMapper mapper;
    private SessionArtifactService service;
    private ArtifactTool tool;

    @BeforeEach
    void setUp() {
        NexusaiPaths.setConfigHomeDirOverride(tmp.resolve("config-home").toString());
        mapper = mock(SessionArtifactMapper.class);
        service = new SessionArtifactService();
        ReflectionTestUtils.setField(service, "artifactMapper", mapper);
        tool = new ArtifactTool(null);
        ReflectionTestUtils.setField(tool, "artifactService", service);
    }

    @AfterEach
    void tearDown() {
        NexusaiPaths.setConfigHomeDirOverride(null);
    }

    // ───────────────────────── helpers ─────────────────────────

    private static ToolUseContext ctx() {
        return ctx(SESSION);
    }

    private static ToolUseContext ctx(String sessionId) {
        return new ToolUseContext("a1234567890abcdef", sessionId, PermissionMode.DEFAULT,
            Map.of(), List.of(), "", new AbortController(), List.of());
    }

    private static ToolUseBlock call(String id, ObjectNode input) {
        return new ToolUseBlock(id, ArtifactTool.NAME, input);
    }

    private static ObjectNode input(String path, String content, String type, String slug) {
        ObjectNode n = JsonNodeFactory.instance.objectNode();
        if (path != null) n.put("path", path);
        n.put("content", content);
        if (type != null) n.put("type", type);
        if (slug != null) n.put("slug", slug);
        return n;
    }

    private static String text(ToolResult<?> result) {
        return ToolResult.renderToolResultPayloadText(result);
    }

    private static JsonNode json(ToolResult<?> result) throws Exception {
        return JSON.readTree(text(result));
    }

    private Path deliverable(String rel) {
        return SessionArtifactService.deliverablesDir(SESSION).resolve(rel);
    }

    // ───────────────────────── 发布即登记 ─────────────────────────

    @Test
    @DisplayName("首次发布 → 落盘 + 返回真实 artifactId（与 DB insert 行一致）/ created=true / 结构化 JSON")
    void firstPublishRegistersAndReturnsId() throws Exception {
        when(mapper.selectOneByQuery(any(QueryWrapper.class))).thenReturn(null);

        Object result = tool.execute(call("c1", input("report.html", "<h1>Hi</h1>", "page", null)), ctx());

        assertThat(result).isInstanceOf(ToolResult.class);
        ToolResult<?> tr = (ToolResult<?>) result;
        assertThat(tr.data()).as("优先结构化 JSON").isInstanceOf(ObjectNode.class);
        JsonNode n = json(tr);

        assertThat(n.get("published").asBoolean()).isTrue();
        assertThat(n.get("created").asBoolean()).isTrue();
        assertThat(n.get("sessionId").asText()).isEqualTo(SESSION);
        assertThat(n.get("kind").asText()).isEqualTo("deliverable");
        assertThat(n.get("type").asText()).isEqualTo("page");
        assertThat(n.get("entry").asText()).isEqualTo("report.html");
        assertThat(n.get("title").asText()).isEqualTo("report.html");
        assertThat(n.get("artifactId").asText()).startsWith("art-");
        assertThat(n.get("updatedAt").asText()).isNotBlank();

        Path f = deliverable("report.html");
        assertThat(Files.exists(f)).isTrue();
        assertThat(Files.readString(f, StandardCharsets.UTF_8)).isEqualTo("<h1>Hi</h1>");
        assertThat(n.get("sizeBytes").asLong()).isEqualTo(Files.size(f));

        var captor = org.mockito.ArgumentCaptor.forClass(SessionArtifactRecord.class);
        verify(mapper).insert(captor.capture());
        SessionArtifactRecord inserted = captor.getValue();
        assertThat(n.get("artifactId").asText())
            .as("工具返回的 id 必须与真正落库的行一致").isEqualTo(inserted.getId());
        assertThat(inserted.getTitle()).isEqualTo("report.html");
        assertThat(inserted.getKind()).isEqualTo("deliverable");
        assertThat(inserted.getLocalPath()).isEqualTo(f.toAbsolutePath().normalize().toString());
    }

    @Test
    @DisplayName("同入口重发 → 同 id、created=false、updatedAt 变化（内容确实变了）")
    void republishSameEntryKeepsIdAndUpdates() throws Exception {
        final SessionArtifactRecord[] stored = new SessionArtifactRecord[1];
        when(mapper.selectOneByQuery(any(QueryWrapper.class))).thenAnswer(inv -> stored[0]);
        doAnswer(inv -> { stored[0] = inv.getArgument(0); return 1; })
            .when(mapper).insert(any(SessionArtifactRecord.class));

        JsonNode first = json((ToolResult<?>) tool.execute(
            call("c1", input("deck/index.html", "<h1>A</h1>", "slide_deck", "deck")), ctx()));
        JsonNode second = json((ToolResult<?>) tool.execute(
            call("c2", input("deck/index.html", "<h1>BBBB</h1>", "slide_deck", "deck")), ctx()));

        assertThat(first.get("created").asBoolean()).isTrue();
        assertThat(second.get("created").asBoolean()).as("重发是更新，不是新建").isFalse();
        assertThat(second.get("artifactId").asText())
            .as("同一入口必须复用同一 DB 行 id").isEqualTo(first.get("artifactId").asText());
        assertThat(second.get("updatedAt").asText())
            .as("内容变化后 updatedAt 必须刷新").isNotEqualTo(first.get("updatedAt").asText());
        assertThat(second.get("sizeBytes").asLong()).isEqualTo("<h1>BBBB</h1>".getBytes(StandardCharsets.UTF_8).length);
        verify(mapper).update(any(SessionArtifactRecord.class), anyBoolean());
    }

    @Test
    @DisplayName("合法子目录入口 → 登记成功（entry/title=相对路径，不依赖单层目录扫描）")
    void subdirectoryEntryIsRegistered() throws Exception {
        when(mapper.selectOneByQuery(any(QueryWrapper.class))).thenReturn(null);

        JsonNode n = json((ToolResult<?>) tool.execute(
            call("c1", input(null, "<html></html>", "data_dashboard", "sales")), ctx()));

        assertThat(n.get("created").asBoolean()).isTrue();
        assertThat(n.get("entry").asText()).isEqualTo("sales/index.html");
        assertThat(n.get("title").asText()).isEqualTo("sales/index.html");
        assertThat(Files.exists(deliverable("sales/index.html"))).isTrue();
        verify(mapper).insert(any(SessionArtifactRecord.class));
    }

    @Test
    @DisplayName("同名不同子目录 → title 不同（唯一键不冲突）⇒ 各自新建，不互相覆盖")
    void sameBasenameDifferentSubdirsDoNotCollide() throws Exception {
        when(mapper.selectOneByQuery(any(QueryWrapper.class))).thenReturn(null);

        JsonNode a = json((ToolResult<?>) tool.execute(
            call("c1", input("a/index.html", "<p>A</p>", "page", null)), ctx()));
        JsonNode b = json((ToolResult<?>) tool.execute(
            call("c2", input("b/index.html", "<p>B</p>", "page", null)), ctx()));

        assertThat(a.get("title").asText()).isEqualTo("a/index.html");
        assertThat(b.get("title").asText()).isEqualTo("b/index.html");
        assertThat(a.get("title").asText()).as("不同子目录不得共享 title/唯一键")
            .isNotEqualTo(b.get("title").asText());
        assertThat(a.get("artifactId").asText()).isNotEqualTo(b.get("artifactId").asText());
        assertThat(Files.readString(deliverable("a/index.html"), StandardCharsets.UTF_8)).isEqualTo("<p>A</p>");
        assertThat(Files.readString(deliverable("b/index.html"), StandardCharsets.UTF_8)).isEqualTo("<p>B</p>");
        verify(mapper, org.mockito.Mockito.times(2)).insert(any(SessionArtifactRecord.class));
    }

    @Test
    @DisplayName("sourceMessageId 来自会话状态注册表（与 ArtifactCollectionHooks 同源）")
    void sourceMessageIdFromStateRegistry() throws Exception {
        when(mapper.selectOneByQuery(any(QueryWrapper.class))).thenReturn(null);
        SessionAgentStateRegistry registry = mock(SessionAgentStateRegistry.class);
        AgentState state = mock(AgentState.class);
        when(registry.get(SESSION)).thenReturn(state);
        when(state.lastUserMessageId()).thenReturn("msg-turn-1");
        ReflectionTestUtils.setField(tool, "stateRegistry", registry);

        JsonNode n = json((ToolResult<?>) tool.execute(
            call("c1", input("report.html", "<h1>x</h1>", "page", null)), ctx()));

        assertThat(n.get("artifactId").asText()).startsWith("art-");
        var captor = org.mockito.ArgumentCaptor.forClass(SessionArtifactRecord.class);
        verify(mapper).insert(captor.capture());
        assertThat(captor.getValue().getSourceMessageId()).isEqualTo("msg-turn-1");
    }

    // ───────────────────────── 失败/边界 ─────────────────────────

    @Test
    @DisplayName("登记失败 → 明确报错（文件已写但不算发布成功）")
    void registrationFailureIsNotReportedAsSuccess() throws Exception {
        when(mapper.selectOneByQuery(any(QueryWrapper.class)))
            .thenThrow(new RuntimeException("db down"));

        String out = text((ToolResult<?>) tool.execute(
            call("c1", input("report.html", "<h1>x</h1>", "page", null)), ctx()));

        assertThat(out).contains("could NOT be registered");
        assertThat(out).as("⛔ 不能把仅落盘当成功").doesNotContain("artifactId");
        assertThat(Files.exists(deliverable("report.html"))).as("文件本身确实已落盘").isTrue();
    }

    @Test
    @DisplayName("未注入登记服务 → 写盘前就报错（不产生假的发布结果）")
    void missingServiceFailsBeforeWriting() {
        ArtifactTool bare = new ArtifactTool(null);   // 不注入 artifactService

        String out = text((ToolResult<?>) bare.execute(
            call("c1", input("report.html", "<h1>x</h1>", "page", null)), ctx()));

        assertThat(out).contains("registration service not wired");
        assertThat(Files.exists(deliverable("report.html"))).isFalse();
    }

    @Test
    @DisplayName("未知类型 → 错误（不落盘、不登记）")
    void unknownTypeRejected() {
        String out = text((ToolResult<?>) tool.execute(
            call("c1", input("x.html", "<p/>", "poster", null)), ctx()));

        assertThat(out).contains("Unknown artifact type").contains("poster");
        assertThat(Files.exists(deliverable("x.html"))).isFalse();
        verify(mapper, never()).insert(any(SessionArtifactRecord.class));
    }

    @Test
    @DisplayName("路径越狱 → 错误（不落盘、不登记）")
    void pathEscapeRejected() {
        String out = text((ToolResult<?>) tool.execute(
            call("c1", input("../escape.html", "<p/>", "page", null)), ctx()));

        assertThat(out).contains("Path escapes");
        assertThat(Files.exists(SessionArtifactService.deliverablesDir(SESSION)
            .resolveSibling("escape.html"))).isFalse();
        verify(mapper, never()).insert(any(SessionArtifactRecord.class));
    }

    @Test
    @DisplayName("已接线 Spring（用户 2026-11-19 裁定：直接接线）")
    void springManaged() {
        assertThat(ArtifactTool.class.getAnnotation(org.springframework.stereotype.Component.class))
            .as("ArtifactTool 是 @Component，自动进工具池")
            .isNotNull();
    }

    // ───────────────────────── NO_SESSION / junction 安全 ─────────────────────────

    @Test
    @DisplayName("NO_SESSION 哨兵 ⇒ 写盘前拒绝（0 新文件 / 0 DB 事件，不留孤儿文件）")
    void noSessionRejectedBeforeWrite() {
        Path noSessionDir = SessionArtifactService.deliverablesDir("no-session");

        String out = text((ToolResult<?>) tool.execute(
            call("c1", input("report.html", "<h1>x</h1>", "page", null)), ctx("no-session")));

        assertThat(out).contains("NO_SESSION");
        assertThat(Files.exists(noSessionDir.resolve("report.html")))
            .as("NO_SESSION 必须在写盘前拒绝 ⇒ 不能留 artifacts/no-session 孤儿文件").isFalse();
        assertThat(Files.notExists(noSessionDir))
            .as("连交付目录都不该被创建").isTrue();
        verify(mapper, never()).selectOneByQuery(any(QueryWrapper.class));
        verify(mapper, never()).insert(any(SessionArtifactRecord.class));
        verify(mapper, never()).update(any(SessionArtifactRecord.class), anyBoolean());
    }

    @Test
    @DisplayName("Windows junction 父目录越界 ⇒ 写盘前拒绝（外部目标 0 新文件、0 登记）")
    void junctionParentEscapeRejected() throws Exception {
        Assumptions.assumeTrue(isWindows(), "junction 语义仅 Windows，跳过（不绕过安全）");
        Path outside = Files.createDirectories(tmp.resolve("junction-tool-outside"));
        Path deliverables = SessionArtifactService.deliverablesDir(SESSION);
        Files.createDirectories(deliverables);
        Path junction = deliverables.resolve("junc-out");
        Assumptions.assumeTrue(createJunction(junction, outside),
            "当前环境不支持 mklink /J，跳过（不绕过安全）");
        try {
            String out = text((ToolResult<?>) tool.execute(
                call("c1", input("junc-out/evil.html", "<p/>", "page", null)), ctx()));

            assertThat(out).as("父目录经 junction 指向目录外 ⇒ 写前 realpath 守卫必须拒绝")
                .contains("Path escapes");
            assertThat(Files.exists(outside.resolve("evil.html")))
                .as("越界路径不得在外部目录创建任何文件").isFalse();
            verify(mapper, never()).insert(any(SessionArtifactRecord.class));
            verify(mapper, never()).update(any(SessionArtifactRecord.class), anyBoolean());
        } finally {
            removeJunction(junction);
        }
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase().contains("win");
    }

    /** 建立 Windows 目录 junction（{@code mklink /J}，一般无需管理员）；失败返回 false（用例 skip）。 */
    private static boolean createJunction(Path link, Path target) {
        try {
            Process p = new ProcessBuilder("cmd", "/c", "mklink", "/J",
                link.toAbsolutePath().toString(), target.toAbsolutePath().toString())
                .redirectErrorStream(true).start();
            if (!p.waitFor(10, java.util.concurrent.TimeUnit.SECONDS)) {
                p.destroyForcibly();
                return false;
            }
            return p.exitValue() == 0 && Files.exists(link);
        } catch (Exception e) {
            return false;
        }
    }

    /** 只删除本用例自己建的 junction（{@code rmdir} 对 junction 只移除链接，不动目标目录内容）。 */
    private static void removeJunction(Path link) {
        try {
            Process p = new ProcessBuilder("cmd", "/c", "rmdir", link.toAbsolutePath().toString())
                .redirectErrorStream(true).start();
            p.waitFor(10, java.util.concurrent.TimeUnit.SECONDS);
        } catch (Exception ignored) {
            // 清理失败不影响断言结论；@TempDir 兜底
        }
    }
}