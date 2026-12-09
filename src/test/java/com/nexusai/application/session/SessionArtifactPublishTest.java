package com.nexusai.application.session;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mybatisflex.core.query.QueryWrapper;
import com.nexusai.application.agent.skill.NexusaiPaths;
import com.nexusai.infra.exception.ValidationException;
import com.nexusai.repository.session.entity.SessionArtifactRecord;
import com.nexusai.repository.session.mapper.SessionArtifactMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 显式发布契约单测 · 纯 JUnit，无 Spring 上下文（mock mapper + mock STOMP）。
 *
 * <p>钉住 2026-12-08 的最小原生发布链：发布返回的真实 id 必须与 STOMP 事件里的 artifact.id 一致；
 * 路径越界/符号链接绕过必须拒绝；DB 登记失败必须冒泡（⛔ 不伪装成功）；用户编辑保存复用
 * {@code pushArtifactUpsert(created=false)} 通知其它预览。
 */
class SessionArtifactPublishTest {

    private static final String SESSION = "sess-publish";
    private static final ObjectMapper JSON = new ObjectMapper();

    @TempDir
    Path tmp;

    private SessionArtifactMapper mapper;
    private SimpMessagingTemplate ws;
    private SessionArtifactService service;

    @BeforeEach
    void setUp() {
        NexusaiPaths.setConfigHomeDirOverride(tmp.resolve("config-home").toString());
        mapper = mock(SessionArtifactMapper.class);
        ws = mock(SimpMessagingTemplate.class);
        service = new SessionArtifactService();
        ReflectionTestUtils.setField(service, "artifactMapper", mapper);
        service.setWsTemplate(ws);
    }

    @AfterEach
    void tearDown() {
        NexusaiPaths.setConfigHomeDirOverride(null);
    }

    private Path writeDeliverable(String rel, String content) throws IOException {
        Path f = SessionArtifactService.deliverablesDir(SESSION).resolve(rel);
        Files.createDirectories(f.getParent());
        Files.writeString(f, content, StandardCharsets.UTF_8);
        return f;
    }

    private static JsonNode parsePayload(Object payload) throws Exception {
        String s = payload instanceof String str ? str : JSON.writeValueAsString(payload);
        return JSON.readTree(s);
    }

    @Test
    @DisplayName("发布返回的 id == STOMP upsert 载荷里的 artifact.id；首事件 created=true")
    void eventIdMatchesPublishedId() throws Exception {
        when(mapper.selectOneByQuery(any(QueryWrapper.class))).thenReturn(null);
        Path f = writeDeliverable("report.html", "<h1>hi</h1>");

        SessionArtifactService.PublishedArtifact pub =
            service.publishArtifactFile(SESSION, f, "page", null, "msg-1");

        ArgumentCaptor<Object> payload = ArgumentCaptor.forClass(Object.class);
        verify(ws).convertAndSend(org.mockito.ArgumentMatchers.eq(
            "/topic/sessions/" + SESSION + "/artifact"), payload.capture());

        JsonNode n = parsePayload(payload.getValue());
        assertThat(n.get("action").asText()).isEqualTo("upsert");
        assertThat(n.get("created").asBoolean()).isTrue();
        assertThat(n.get("sessionId").asText()).isEqualTo(SESSION);
        assertThat(n.get("artifact").get("id").asText()).as("事件 id == 返回 id").isEqualTo(pub.artifactId());
        assertThat(n.get("artifact").get("kind").asText()).isEqualTo("deliverable");
    }

    @Test
    @DisplayName("路径越界（不在交付物目录内）→ ValidationException")
    void pathOutsideDeliverablesRejected() throws IOException {
        Path outside = Files.writeString(tmp.resolve("outside.html"), "x", StandardCharsets.UTF_8);

        assertThatThrownBy(() -> service.publishArtifactFile(SESSION, outside, "page", null, null))
            .isInstanceOf(ValidationException.class)
            .hasMessageContaining("越界");
    }

    @Test
    @DisplayName("符号链接绕过（目录内链接指向目录外）→ ValidationException")
    void symlinkBypassRejected() throws Exception {
        Path outside = Files.writeString(tmp.resolve("secret.html"), "x", StandardCharsets.UTF_8);
        Path link = SessionArtifactService.deliverablesDir(SESSION).resolve("linked.html");
        Files.createDirectories(link.getParent());
        try {
            Files.createSymbolicLink(link, outside);
        } catch (UnsupportedOperationException | IOException | SecurityException e) {
            Assumptions.assumeTrue(false, "当前环境无法创建符号链接，跳过：" + e.getMessage());
        }

        assertThatThrownBy(() -> service.publishArtifactFile(SESSION, link, "page", null, null))
            .isInstanceOf(ValidationException.class)
            .hasMessageContaining("符号链接");
    }

    @Test
    @DisplayName("DB 登记失败 → 异常冒泡（不吞、不伪装成已发布）")
    void dbFailurePropagates() throws IOException {
        when(mapper.selectOneByQuery(any(QueryWrapper.class)))
            .thenThrow(new RuntimeException("db down"));
        Path f = writeDeliverable("report.html", "<h1>x</h1>");

        assertThatThrownBy(() -> service.publishArtifactFile(SESSION, f, "page", null, null))
            .isInstanceOf(RuntimeException.class)
            .hasMessageContaining("db down");
    }

    @Test
    @DisplayName("用户编辑保存（PUT /content）→ 复用 pushArtifactUpsert(created=false) 通知其它预览")
    void editPushesUpdateEvent() throws Exception {
        Path f = writeDeliverable("edit.html", "old");
        SessionArtifactRecord row = new SessionArtifactRecord();
        row.setId("art-edit");
        row.setSessionId(SESSION);
        row.setKind("deliverable");
        row.setTitle("edit.html");
        row.setLocalPath(f.toAbsolutePath().normalize().toString());
        row.setSizeBytes((long) "old".length());
        row.setUpdatedAt("2026-12-08T00:00:00Z");
        when(mapper.selectOneByQuery(any(QueryWrapper.class))).thenReturn(row);

        service.writeTextContent(SESSION, "art-edit", "new content");

        ArgumentCaptor<Object> payload = ArgumentCaptor.forClass(Object.class);
        verify(ws).convertAndSend(org.mockito.ArgumentMatchers.eq(
            "/topic/sessions/" + SESSION + "/artifact"), payload.capture());
        JsonNode n = parsePayload(payload.getValue());
        assertThat(n.get("created").asBoolean()).as("编辑是更新事件").isFalse();
        assertThat(n.get("artifact").get("id").asText()).isEqualTo("art-edit");
        assertThat(n.get("artifact").get("sizeBytes").asLong()).isEqualTo("new content".length());
        verify(mapper).update(any(SessionArtifactRecord.class), anyBoolean());
        assertThat(Files.readString(f, StandardCharsets.UTF_8)).isEqualTo("new content");
    }

    @Test
    @DisplayName("Windows junction 越界（父目录链接指向目录外）→ ValidationException，外部目标不登记")
    void junctionEscapeRejected() throws Exception {
        Assumptions.assumeTrue(isWindows(), "junction 语义仅 Windows，跳过（不绕过安全）");
        Path outside = Files.createDirectories(tmp.resolve("junction-service-outside"));
        Files.writeString(outside.resolve("evil.html"), "x", StandardCharsets.UTF_8);
        Path deliverables = SessionArtifactService.deliverablesDir(SESSION);
        Files.createDirectories(deliverables);
        Path junction = deliverables.resolve("junc-out");
        Assumptions.assumeTrue(createJunction(junction, outside),
            "当前环境不支持 mklink /J，跳过（不绕过安全）");
        try {
            Path viaJunction = junction.resolve("evil.html");
            assertThat(Files.exists(viaJunction)).as("junction 能解析到同一文件").isTrue();

            assertThatThrownBy(() -> service.publishArtifactFile(SESSION, viaJunction, "page", null, null))
                .as("realpath 双检必须识别 junction 把文件指到目录外")
                .isInstanceOf(ValidationException.class)
                .hasMessageContaining("越界");
            // 越界不得入库（外部文件是测试自己在外部目录造的）
            verify(mapper, never()).insert(any(SessionArtifactRecord.class));
            verify(mapper, never()).update(any(SessionArtifactRecord.class), anyBoolean());
        } finally {
            removeJunction(junction);
        }
    }

    @Test
    @DisplayName("同内容同 size、固定 mtime 显式重发 → 仍是同一 id，但 updatedAt 严格前进、created=false、每次发布恰好一条事件")
    void explicitRepublishForcesNewVersionEvenWhenFileUnchanged() throws Exception {
        SessionArtifactRecord[] stored = new SessionArtifactRecord[1];
        when(mapper.selectOneByQuery(any(QueryWrapper.class))).thenAnswer(inv -> stored[0]);
        doAnswer(inv -> { stored[0] = inv.getArgument(0); return 1; })
            .when(mapper).insert(any(SessionArtifactRecord.class));

        Path f = writeDeliverable("fixed.html", "<h1>same</h1>");
        SessionArtifactService.PublishedArtifact first =
            service.publishArtifactFile(SESSION, f, "page", null, null);
        long size = Files.size(f);
        // 模拟「内容/size 相同、mtime 未前进」（生成器确定性输出 / 保留时间戳的拷贝 / 粗粒度 FS）。
        Files.setLastModifiedTime(f, FileTime.from(Instant.parse("2000-01-01T00:00:00Z")));
        SessionArtifactService.PublishedArtifact second =
            service.publishArtifactFile(SESSION, f, "page", null, null);

        assertThat(second.created()).as("重发不是新建").isFalse();
        assertThat(second.artifactId()).as("同一入口复用同一 DB 行 id").isEqualTo(first.artifactId());
        assertThat(second.sizeBytes()).isEqualTo(size);
        // 用户裁定：显式发布必须能驱动前端刷新，不能把「通常 mtime 会变」当契约。
        assertThat(second.updatedAt()).as("updatedAt 文本必须变（前端 revision 的组成部分）")
            .isNotEqualTo(first.updatedAt());
        assertThat(Instant.parse(second.updatedAt())).as("updatedAt 必须严格晚于上次确认值")
            .isAfter(Instant.parse(first.updatedAt()));
        assertThat(stored[0].getUpdatedAt()).as("真实 DB 行 updatedAt 同步推进")
            .isEqualTo(second.updatedAt());
        verify(mapper, times(1)).update(any(SessionArtifactRecord.class), anyBoolean());
        verify(mapper, times(1)).insert(any(SessionArtifactRecord.class));

        // 每次显式发布恰好一条 upsert 事件：首次 created=true、重发 created=false。
        ArgumentCaptor<Object> payload = ArgumentCaptor.forClass(Object.class);
        verify(ws, times(2)).convertAndSend(
            org.mockito.ArgumentMatchers.eq("/topic/sessions/" + SESSION + "/artifact"), payload.capture());
        JsonNode firstEvent = parsePayload(payload.getAllValues().get(0));
        JsonNode secondEvent = parsePayload(payload.getAllValues().get(1));
        assertThat(firstEvent.get("created").asBoolean()).isTrue();
        assertThat(secondEvent.get("created").asBoolean()).as("重发是更新事件").isFalse();
        assertThat(secondEvent.get("artifact").get("id").asText()).isEqualTo(second.artifactId());
        assertThat(secondEvent.get("artifact").get("updatedAt").asText())
            .as("事件里的 updatedAt 就是新版本，前端据此刷新").isEqualTo(second.updatedAt());
    }

    @Test
    @DisplayName("显式发布遇到「上次确认值在未来」（同毫秒/时钟回拨）→ updatedAt 仍严格前进")
    void explicitRepublishAdvancesUpdatedAtWhenPreviousIsAheadOfClock() throws Exception {
        SessionArtifactRecord row = new SessionArtifactRecord();
        row.setId("art-future");
        row.setSessionId(SESSION);
        row.setKind("deliverable");
        Path f = writeDeliverable("future.html", "<h1>same</h1>");
        row.setTitle("future.html");
        row.setLocalPath(f.toAbsolutePath().normalize().toString());
        row.setSizeBytes(Files.size(f));
        String future = java.time.OffsetDateTime.now().plusMinutes(10).toString();
        row.setUpdatedAt(future);
        when(mapper.selectOneByQuery(any(QueryWrapper.class))).thenReturn(row);

        SessionArtifactService.PublishedArtifact pub =
            service.publishArtifactFile(SESSION, f, "page", null, null);

        assertThat(pub.created()).isFalse();
        assertThat(pub.artifactId()).isEqualTo("art-future");
        assertThat(Instant.parse(pub.updatedAt())).as("时钟回拨也不能让版本倒退")
            .isAfter(Instant.parse(future));
        verify(mapper, times(1)).update(any(SessionArtifactRecord.class), anyBoolean());
        verify(ws, times(1)).convertAndSend(
            org.mockito.ArgumentMatchers.eq("/topic/sessions/" + SESSION + "/artifact"), any(Object.class));
    }

    @Test
    @DisplayName("连续两次显式发布（可能同毫秒）→ 版本号逐次递增")
    void consecutiveExplicitPublishesIncrementVersion() throws Exception {
        SessionArtifactRecord[] stored = new SessionArtifactRecord[1];
        when(mapper.selectOneByQuery(any(QueryWrapper.class))).thenAnswer(inv -> stored[0]);
        doAnswer(inv -> { stored[0] = inv.getArgument(0); return 1; })
            .when(mapper).insert(any(SessionArtifactRecord.class));
        Path f = writeDeliverable("twice.html", "<h1>v</h1>");

        SessionArtifactService.PublishedArtifact v1 =
            service.publishArtifactFile(SESSION, f, "page", null, null);
        SessionArtifactService.PublishedArtifact v2 =
            service.publishArtifactFile(SESSION, f, "page", null, null);
        SessionArtifactService.PublishedArtifact v3 =
            service.publishArtifactFile(SESSION, f, "page", null, null);

        assertThat(Instant.parse(v2.updatedAt())).isAfter(Instant.parse(v1.updatedAt()));
        assertThat(Instant.parse(v3.updatedAt())).isAfter(Instant.parse(v2.updatedAt()));
        assertThat(v2.created()).isFalse();
        assertThat(v3.created()).isFalse();
        verify(ws, times(3)).convertAndSend(
            org.mockito.ArgumentMatchers.eq("/topic/sessions/" + SESSION + "/artifact"), any(Object.class));
    }

    @Test
    @DisplayName("目录扫描/写盘旁路：同 size 且 mtime 未前进 ⇒ 不刷新 updatedAt、不推事件（保留既有去重）")
    void scanPathKeepsUnchangedDedupe() throws Exception {
        SessionArtifactRecord[] stored = new SessionArtifactRecord[1];
        when(mapper.selectOneByQuery(any(QueryWrapper.class))).thenAnswer(inv -> stored[0]);
        doAnswer(inv -> { stored[0] = inv.getArgument(0); return 1; })
            .when(mapper).insert(any(SessionArtifactRecord.class));
        Path f = writeDeliverable("scan.html", "<h1>same</h1>");

        assertThat(service.syncDeliverableForPath(SESSION, f.toString(), null)).isTrue();
        String confirmed = stored[0].getUpdatedAt();
        Files.setLastModifiedTime(f, FileTime.from(Instant.parse("2000-01-01T00:00:00Z")));

        assertThat(service.syncDeliverableForPath(SESSION, f.toString(), null)).as("旁路仍返回已处理").isTrue();

        assertThat(stored[0].getUpdatedAt()).as("扫描不得推进时间戳（否则旧产物被顶到最新）").isEqualTo(confirmed);
        verify(mapper, never()).update(any(SessionArtifactRecord.class), anyBoolean());
        verify(ws, times(1)).convertAndSend(
            org.mockito.ArgumentMatchers.eq("/topic/sessions/" + SESSION + "/artifact"), any(Object.class));
    }

    @Test
    @DisplayName("同名不同子目录 → 各自新建、id/title 不回归（身份=相对入口路径）")
    void sameNameDifferentDirectoriesKeepDistinctIdentity() throws Exception {
        when(mapper.selectOneByQuery(any(QueryWrapper.class))).thenReturn(null);
        ArgumentCaptor<SessionArtifactRecord> inserted = ArgumentCaptor.forClass(SessionArtifactRecord.class);
        doAnswer(inv -> 1).when(mapper).insert(inserted.capture());

        Path a = writeDeliverable("a/index.html", "<h1>a</h1>");
        Path b = writeDeliverable("b/index.html", "<h1>b</h1>");
        SessionArtifactService.PublishedArtifact pa =
            service.publishArtifactFile(SESSION, a, "page", null, null);
        SessionArtifactService.PublishedArtifact pb =
            service.publishArtifactFile(SESSION, b, "page", null, null);

        assertThat(pa.artifactId()).isNotEqualTo(pb.artifactId());
        assertThat(pa.title()).isEqualTo("a/index.html");
        assertThat(pb.title()).isEqualTo("b/index.html");
        assertThat(pa.created()).isTrue();
        assertThat(pb.created()).isTrue();
        assertThat(inserted.getAllValues()).extracting(SessionArtifactRecord::getTitle)
            .containsExactly("a/index.html", "b/index.html");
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