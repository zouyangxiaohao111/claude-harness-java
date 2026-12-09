package com.nexusai.application.agent.tool.impl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.nexusai.application.agent.AgentState;
import com.nexusai.application.agent.SessionAgentStateRegistry;
import com.nexusai.application.agent.tool.AgentToolResult;
import com.nexusai.application.agent.tool.Tool;
import com.nexusai.application.agent.tool.ToolResult;
import com.nexusai.application.agent.tool.ToolNameConstants;
import com.nexusai.application.agent.tool.ToolUseBlock;
import com.nexusai.application.agent.tool.ToolUseContext;
import com.nexusai.application.session.SessionArtifactService;
import com.nexusai.common.SessionKeys;
import com.nexusai.infra.util.AtomicFileWriter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;

/**
 * Artifact（本地版）· 语义对齐 claude.exe 2.1.328 的 {@code ArtifactTool}，发布目标改为本地。
 *
 * <h2>CC 原语义</h2>
 * <p>CC 的 Artifact 把 HTML/文件发布到 Anthropic 托管 frame 服务（{@code /api/frame/upload}、
 * {@code /api/frame/deploy/prepare}），返回 {@code slug}/{@code share_url}；产物类型包括
 * slide deck / presentation / visual design / data dashboard。
 *
 * <h2>本仓映射（2026-11-19 用户裁定）</h2>
 * <ul>
 *   <li>不发布到托管：写入会话交付物目录
 *       {@link SessionArtifactService#deliverablesDir(String)}（{@code artifacts/{session}/deliverables}）。</li>
 *   <li><b>2026-12-08 发布即登记</b>：写盘成功后立即调用
 *       {@link SessionArtifactService#publishArtifactFile}，复用既有 DB upsert + STOMP 推送，
 *       返回真实 {@code artifactId}/{@code created}/{@code updatedAt}。
 *       {@code created} = DB 行是否新建（⛔ 不再是「文件是否存在」）；子目录产物也当场入库，
 *       不再依赖「单层目录扫描」。</li>
 *   <li>产物类型白名单：slide_deck / presentation / visual_design / data_dashboard / page。</li>
 *   <li><b>2026-11-19 用户裁定：已接线 Spring</b>（{@code @Component}，自动进工具池）；
 *       协调者模式仍不直接发放（协调者把发布委派给 worker，worker 白名单已含 Artifact）。</li>
 * </ul>
 *
 * <p>入参避免数组：单文件发布 = {@code path}（相对 deliverables）+ {@code content} +
 * {@code type} + 可选 {@code slug}。
 */
@Component
public class ArtifactTool implements Tool {

    private static final Logger log = LoggerFactory.getLogger(ArtifactTool.class);

    public static final String NAME = ToolNameConstants.ARTIFACT_TOOL_NAME;

    /** 产物类型白名单（CC 文案列举的四类 + 通用 page）。 */
    public static final Set<String> ARTIFACT_TYPES = Set.of(
        "slide_deck", "presentation", "visual_design", "data_dashboard", "page");

    private static final String DEFAULT_PATH = "index.html";

    /** 默认根 = 会话 deliverables 目录；测试可注入临时根。 */
    private final Path rootOverride;

    /**
     * 产物登记服务（发布即入库 + 推 STOMP）。
     *
     * <p>⛔ 没有它就不能把「只落盘」当发布成功：工具会明确报错，而不是返回一个假的 artifact。
     * 生产由 Spring 注入；单测经 {@code ReflectionTestUtils} 注入（或构造后 setter）。
     */
    @Autowired(required = false)
    private SessionArtifactService artifactService;

    /**
     * 会话在飞状态注册表 · 取本轮 {@code userMessageId} 作为产物归属（与
     * {@code ArtifactCollectionHooks} 同源：PostToolUse 的 context 只有 sessionId，没有 messageId）。
     */
    @Autowired(required = false)
    private SessionAgentStateRegistry stateRegistry;

    public ArtifactTool() {
        this(null);
    }

    /** 测试注入构造器（不依赖 Spring / 数据根）。 */
    public ArtifactTool(Path rootOverride) {
        this.rootOverride = rootOverride;
    }

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public String description() {
        return "Publish an HTML artifact page for the user to read or share. Use it for reports, "
            + "slide decks, presentations, visual designs, and data dashboards. The artifact is stored "
            + "in this session's deliverables directory and appears in the artifacts panel; "
            + "do not write a .md file as the deliverable when an HTML page fits.";
    }

    @Override
    public String prompt() {
        return description();
    }

    @Override
    public JsonNode inputSchema() {
        ObjectNode schema = JsonNodeFactory.instance.objectNode();
        schema.put("type", "object");
        ObjectNode props = schema.putObject("properties");

        ObjectNode path = props.putObject("path");
        path.put("type", "string");
        path.put("description",
            "Path of the artifact file relative to the deliverables directory, e.g. 'report.html' "
                + "or 'deck/index.html'. Defaults to '<slug>/index.html', or 'index.html' without a slug.");

        ObjectNode content = props.putObject("content");
        content.put("type", "string");
        content.put("description", "The artifact file content (normally a complete HTML document).");

        ObjectNode type = props.putObject("type");
        type.put("type", "string");
        ArrayNode typeEnum = JsonNodeFactory.instance.arrayNode();
        typeEnum.add("slide_deck").add("presentation").add("visual_design").add("data_dashboard").add("page");
        type.set("enum", typeEnum);
        type.put("description", "Artifact type: slide_deck, presentation, visual_design, data_dashboard, page.");

        ObjectNode slug = props.putObject("slug");
        slug.put("type", "string");
        slug.put("description", "Optional kebab-case slug for the artifact; used as the default subdirectory.");

        ArrayNode required = schema.putArray("required");
        required.add("content");
        schema.put("additionalProperties", false);
        return schema;
    }

    @Override
    public boolean isReadOnly(JsonNode input) {
        return false;
    }

    @Override
    public boolean isConcurrencySafe(JsonNode input) {
        return false;
    }

    @Override
    public AgentToolResult<?> execute(ToolUseBlock call) {
        return execute(call, null);
    }

    @Override
    public AgentToolResult<?> execute(ToolUseBlock call, ToolUseContext ctx) {
        JsonNode input = call.input();
        if (input == null || !input.hasNonNull("content")) {
            return ToolResult.error(call.id(), "Missing required parameter: content");
        }
        String content = input.get("content").asText();
        if (content.isBlank()) {
            return ToolResult.error(call.id(), "content must not be empty");
        }
        String type = input.path("type").asText("page").trim();
        if (!ARTIFACT_TYPES.contains(type)) {
            return ToolResult.error(call.id(),
                "Unknown artifact type '" + type + "'; expected one of " + ARTIFACT_TYPES);
        }
        String slug = input.path("slug").asText("").trim();
        String rawPath = input.path("path").asText("").trim();
        if (rawPath.isEmpty()) {
            rawPath = (slug.isEmpty() ? "" : slug + "/") + DEFAULT_PATH;
        }

        String sessionId = ctx != null ? ctx.sessionId() : null;
        Path base;
        if (rootOverride != null) {
            base = rootOverride;
        } else if (sessionId != null && !sessionId.isBlank()) {
            base = SessionArtifactService.deliverablesDir(sessionId);
        } else {
            return ToolResult.error(call.id(), "Artifact requires a session id (or an injected root)");
        }
        base = base.toAbsolutePath().normalize();
        Path target = base.resolve(rawPath).normalize();
        if (!target.startsWith(base)) {
            return ToolResult.error(call.id(), "Path escapes the deliverables directory: " + rawPath);
        }
        // [publish-registration 2026-12-08] 发布必须能登记；没有服务就不写盘、更不报成功。
        if (artifactService == null) {
            return ToolResult.error(call.id(),
                "Artifact publishing is unavailable (registration service not wired); nothing was published.");
        }
        if (sessionId == null || sessionId.isBlank()) {
            return ToolResult.error(call.id(), "Artifact requires a session id to register the artifact");
        }
        // [publish-no-session 2026-12-08] NO_SESSION 哨兵必须在**写盘之前**拒绝：判据与
        //   SessionArtifactService.publishArtifactFile 同源（SessionKeys.isNoSession），⛔ 不复制成
        //   另一套正则；否则文件先落盘、登记阶段才拒 ⇒ artifacts/no-session/ 留下孤儿文件。
        if (SessionKeys.isNoSession(sessionId)) {
            return ToolResult.error(call.id(),
                "Artifact requires a real session id (NO_SESSION sentinel rejected); nothing was published.");
        }
        // 写前守卫：符号链接 / 父目录 realpath 越界（写后 Service 还会再以 realpath 双检一次）。
        try {
            if (Files.isSymbolicLink(target)) {
                return ToolResult.error(call.id(), "Refusing to publish through a symbolic link: " + rawPath);
            }
            Path realBase = Files.exists(base) ? base.toRealPath() : base;
            Path parent = target.getParent();
            if (parent != null && Files.exists(parent) && !parent.toRealPath().startsWith(realBase)) {
                return ToolResult.error(call.id(), "Path escapes the deliverables directory: " + rawPath);
            }
        } catch (IOException e) {
            return ToolResult.error(call.id(), "Failed to validate artifact path: " + e.getMessage());
        }

        try {
            if (target.getParent() != null) {
                Files.createDirectories(target.getParent());
            }
            // 收口到原子写（同目录临时文件 + fsync + ATOMIC_MOVE + 字节数校验；不承诺报告内容完整）
            AtomicFileWriter.writeUtf8(target, content);
        } catch (IOException e) {
            log.warn("[Artifact] 本地发布失败 target={}: {}", target, e.getMessage());
            return ToolResult.error(call.id(), "Failed to write artifact: " + e.getMessage());
        }

        // ⭐ 发布即登记（复用 SessionArtifactService 既有 upsert + pushArtifactUpsert）：
        //   拿到真实 artifactId / updatedAt / created，子目录也立刻入库（不再依赖单层目录扫描）。
        SessionArtifactService.PublishedArtifact published;
        try {
            published = artifactService.publishArtifactFile(sessionId, target, type, null,
                sourceMessageIdOf(sessionId));
        } catch (Throwable t) {
            log.warn("[Artifact] 文件已写但登记失败 target={} session={}: {}", target, sessionId, t.toString());
            // 文件已在盘上，但**没有**登记成产物 ⇒ 如实说明，绝不伪装发布成功。
            return ToolResult.error(call.id(),
                "Artifact file was written to " + target + " but could NOT be registered in the artifacts "
                    + "panel (" + t.getMessage() + "). Treat this as a failed publish.");
        }

        ObjectNode out = JsonNodeFactory.instance.objectNode();
        out.put("published", true);
        out.put("artifactId", published.artifactId());
        out.put("sessionId", published.sessionId());
        out.put("type", published.type());
        out.put("kind", published.kind());
        out.put("entry", published.entry());
        out.put("title", published.title());
        if (published.sizeBytes() == null) {
            out.putNull("sizeBytes");
        } else {
            out.put("sizeBytes", published.sizeBytes());
        }
        out.put("updatedAt", published.updatedAt());
        out.put("created", published.created());
        out.put("localPath", target.toString());
        if (log.isInfoEnabled()) {
            log.info("[Artifact] 发布 artifactId={} created={} type={} session={} entry={}",
                published.artifactId(), published.created(), type, sessionId, published.entry());
        }
        return ToolResult.success(call.id(), out);
    }

    /**
     * 取本轮 userMessageId（产物归属键）· 与 {@code ArtifactCollectionHooks#userMessageIdOf} 同源。
     *
     * <p>取不到 → {@code null}（归属未知）；⛔ 不编一个假 id。
     */
    private String sourceMessageIdOf(String sessionId) {
        if (stateRegistry == null || sessionId == null || sessionId.isBlank()) {
            return null;
        }
        try {
            AgentState state = stateRegistry.get(sessionId);
            if (state == null) {
                return null;
            }
            String id = state.lastUserMessageId();
            return id == null || id.isBlank() ? null : id;
        } catch (Throwable t) {
            log.warn("[Artifact] 取本轮 userMessageId 失败（归属记为未知） session={}: {}",
                sessionId, t.toString());
            return null;
        }
    }
}
