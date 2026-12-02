package com.nexusai.application.agent.subagent.external;

import com.nexusai.application.agent.subagent.AgentDefinition;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 外部 CLI 运行时目录 · 「自动感知」的单一数据源。
 *
 * <p><b>为什么是数据而不是硬编码工厂</b>（照 OpenDesign {@code RuntimeAgentDef} 的思路）：
 * 每接一个新 CLI 只加一条 {@link RuntimePreset}，探测/建 agent/前端展示全部自动跟上。
 * ⛔ 不要为某个 CLI 写分支类。
 *
 * <p><b>与 md 定义的关系</b>：这里的内置预设 = 「装了就能用」的默认模板；
 * 用户在 {@code agents/*.md} 里写的 {@code runtime:} 会覆盖同名模板（md 优先）。
 */
public final class ExternalRuntimeCatalog {

    /**
     * 推理强度如何落到 argv（照 OpenDesign 的 agent def 逐家核实）。
     *
     * <p>⛔ 不要统一成一种写法：codex 认 {@code -c model_reasoning_effort="x"}、
     * pi 认 {@code --thinking x}、opencode 是**按模型**的 variant（{@code --variant x}），
     * claude CLI 根本没有对应开关。
     */
    public enum ReasoningStyle {
        /** 该 CLI 不支持推理强度（claude）。 */
        NONE,
        /** codex：{@code -c model_reasoning_effort="<id>"} */
        CODEX_CONFIG,
        /** pi：{@code --thinking <id>} */
        PI_THINKING,
        /** opencode：{@code --variant <id>}（仅当模型声明了该 variant） */
        OPENCODE_VARIANT,
        /** agy（Antigravity CLI）：{@code --effort <id>}（2026-11-26 由 {@code agy --help} 核实） */
        AGY_EFFORT
    }

    /**
     * 一个可感知的运行时预设。
     *
     * @param runtime          运行时 id（与 md 里 {@code runtime:} 对齐）
     * @param displayName      前端显示名
     * @param bin              主可执行名
     * @param fallbackBins     备用名
     * @param binEnv           自定义可执行路径的环境变量（{@code CLAUDE_BIN} / {@code CODEX_BIN}）
     * @param args             argv 模板（含 {prompt}）
     * @param streamFormat     输出协议
     * @param configDirEnv     该 CLI 认的「配置目录」环境变量（null = 不支持覆盖）
     * @param baseUrlEnv       该 CLI 认的「API base URL」环境变量（null = 按 provider 走配置文件）
     * @param apiKeyEnvs       该 CLI 认的「API key」环境变量（**有序**，可多个；空 = 用自身登录态）
     * @param fallbackModels   内置模型列表（实时拉取失败时展示）
     * @param reasoningOptions 推理强度档位 id（空 = 该 CLI 不支持）
     * @param reasoningStyle   推理强度怎么拼进 argv
     * @param listModelsArgs   实时拉取模型的子命令（空 = 不支持，只能用内置列表）
     * @param notes            给用户看的一句话说明（前端 tooltip）
     */
    public record RuntimePreset(
            String runtime,
            String displayName,
            String bin,
            List<String> fallbackBins,
            String binEnv,
            List<String> args,
            String streamFormat,
            String configDirEnv,
            String baseUrlEnv,
            List<String> apiKeyEnvs,
            List<String> fallbackModels,
            List<String> reasoningOptions,
            ReasoningStyle reasoningStyle,
            List<String> listModelsArgs,
            /**
             * 一行短描述（展示用，如「Anthropic 官方 CLI」）。
             *
             * <p>与 {@link #notes} 的区别：notes 是给 tooltip 的完整说明，
             * tagline 是列表行里紧跟在名称后面的那半句 —— 太长会把名称挤掉。
             */
            String tagline,
            String notes,
            /**
             * 会话续接参数模板（{@code {conversation}} 占位）· 空 = 不支持 resume。
             *
             * <p>2026-11-28 按各家 CLI 实测/文档：agy {@code --conversation <id>}；
             * claude {@code --resume <id>}；codex {@code exec resume <thread_id>}；
             * opencode {@code -s <id>}。null/空 ⇒ SendMessage 到已结束的子代理时明确报
             * {@code runtime_unsupported}，不假装续上。
             */
            List<String> resumeArgs,
            /**
             * 从流事件里取会话 id 的路径（如 agy {@code init.conversation_id}、codex
             * {@code thread.started.thread_id}）；null = 由我们用首轮自铸 id（claude 形态）。
             */
            String conversationFromInit,
            /**
             * 续接参数的插入锚点（argv 里的一个字面量，如 codex 的 {@code exec}）。
             * resumeArgs 插到该 token 之后；null = 追加到 argv 末尾。
             *
             * <p>为什么需要：codex 的续接形态是 {@code codex exec resume <id> ...}，
             * 必须紧跟 `exec`；追加末尾会变成 prompt 之后的多余参数。
             */
            String resumeAnchor,
            /**
             * prompt 走 stdin 的编码格式；null = 不走 stdin 常驻（一次性 spawn，行为不变）。
             *
             * <p>只有 claude 声明 {@code "stream-json"}：以
             * {@code -p --input-format stream-json --output-format stream-json --verbose}
             * 启动后，进程在 turn 之间保持存活，每一轮 prompt 以
             * {@code {"type":"user","message":{"role":"user","content":[{"type":"text","text":"…"}]}}}
             * 帧逐行写入 stdin（2.1.332 真机两轮：第二轮答出第一轮暗号）。
             * turn 结束事件 = {@code {"type":"result"}}（⛔ 不是进程退出）。
             *
             * <p>⛔ 其余 CLI 必须保持 null：codex/pi/opencode 没有可用的多轮 stdin 协议，
             * 改成常驻会挂住等 stdin（真机踩过）。空值 ⇒ 老路径零变化。
             */
            String stdinInputFormat
    ) {
        /** 旧 16 参构造（无 resume / stdin 能力）· 兼容既有预设与测试。 */
        public RuntimePreset(String runtime, String displayName, String bin, List<String> fallbackBins,
                             String binEnv, List<String> args, String streamFormat,
                             String configDirEnv, String baseUrlEnv, List<String> apiKeyEnvs,
                             List<String> fallbackModels, List<String> reasoningOptions,
                             ReasoningStyle reasoningStyle, List<String> listModelsArgs,
                             String tagline, String notes) {
            this(runtime, displayName, bin, fallbackBins, binEnv, args, streamFormat,
                    configDirEnv, baseUrlEnv, apiKeyEnvs, fallbackModels, reasoningOptions,
                    reasoningStyle, listModelsArgs, tagline, notes, List.of(), null, null, null);
        }

        /** 19 参构造（有 resume、无 stdin 常驻）· 兼容已有四家的声明。 */
        public RuntimePreset(String runtime, String displayName, String bin, List<String> fallbackBins,
                             String binEnv, List<String> args, String streamFormat,
                             String configDirEnv, String baseUrlEnv, List<String> apiKeyEnvs,
                             List<String> fallbackModels, List<String> reasoningOptions,
                             ReasoningStyle reasoningStyle, List<String> listModelsArgs,
                             String tagline, String notes,
                             List<String> resumeArgs, String conversationFromInit, String resumeAnchor) {
            this(runtime, displayName, bin, fallbackBins, binEnv, args, streamFormat,
                    configDirEnv, baseUrlEnv, apiKeyEnvs, fallbackModels, reasoningOptions,
                    reasoningStyle, listModelsArgs, tagline, notes,
                    resumeArgs, conversationFromInit, resumeAnchor, null);
        }

        /** 是否支持跨轮 resume。 */
        public boolean supportsResume() {
            return resumeArgs != null && !resumeArgs.isEmpty();
        }

        /** 是否支持 stdin 常驻多轮（目前只有 claude stream-json）。 */
        public boolean supportsPersistentStdin() {
            return stdinInputFormat != null && !stdinInputFormat.isBlank();
        }

        /** 是否支持从页面覆盖连接信息。 */
        public boolean configurable() {
            return configDirEnv != null || baseUrlEnv != null
                    || !apiKeyEnvs.isEmpty() || binEnv != null;
        }

        /** 是否支持推理强度。 */
        public boolean supportsReasoning() {
            return reasoningStyle != ReasoningStyle.NONE && !reasoningOptions.isEmpty();
        }
    }

    /**
     * 内置预设表。顺序 = 前端展示顺序（常用在前）。
     *
     * <p>每条命令都是**2026-11-04 真机实测过**的形态，不是照文档猜的：
     * 参数错一个就会静默拿到空输出或挂住等 stdin。
     */
    private static final List<String> VERSION_ARGS = List.of("--version");

    private static final List<RuntimePreset> PRESETS = List.of(
        // 环境变量名全部是 2026-11-04 从本机二进制/PATH + OpenDesign agent def 双向核实的。
        // ⚠️ 每家的「key 变量名」不止一个：claude 认 ANTHROPIC_API_KEY 与 ANTHROPIC_AUTH_TOKEN。
        //   顺序与 OpenDesign 的 AGENT_CLI_ENV_KEYS 保持一致（它是 Set，这里用 List 固定展示顺序，
        //   同时决定旧单 key 列 {@code __default__} 映射到哪个变量 —— 取第一个）。
        new RuntimePreset("claude", "Claude Code", "claude", List.of("claude"),
                "CLAUDE_BIN",
                // stdin 常驻形态（2026-11-28 真机 2.1.332 两轮已验）：
                //   `-p --input-format stream-json --output-format stream-json --verbose`
                //   prompt 不再占 argv 位，改为逐轮写 stdin 帧；进程跨 turn 不退出。
                // ⛔ 少了 --input-format，claude 会把第一帧当普通文本 prompt 读一次就退出。
                List.of("-p", "--input-format", "stream-json",
                        "--output-format", "stream-json", "--verbose"),
                "claude-stream-json",
                "CLAUDE_CONFIG_DIR", "ANTHROPIC_BASE_URL",
                List.of("ANTHROPIC_API_KEY", "ANTHROPIC_AUTH_TOKEN"),
                // claude 没有可枚举的模型子命令 ⇒ 用别名（OpenDesign 同样如此）
                List.of("sonnet", "opus", "haiku"),
                List.of(),
                ReasoningStyle.NONE,
                List.of(),
                "Anthropic 官方 CLI",
                "Claude Code CLI；不配置时用你自己的 claude 登录态",
                // 续接：`claude --resume <session-id>`（追加末尾安全；prompt 走 stdin）
                List.of("--resume", "{conversation}"),
                "system.session_id",
                null,
                // 唯一声明 stdin 常驻的一家（见字段 javadoc）
                "stream-json"),
        new RuntimePreset("codex", "Codex CLI", "codex", List.of("codex"),
                "CODEX_BIN",
                // --skip-git-repo-check：不在 git 仓库里会直接拒跑
                // --json：拿 JSONL 结构化事件（否则输出混日志文本）
                List.of("exec", "--skip-git-repo-check", "--json", "{prompt}"),
                "codex-jsonl",
                "CODEX_HOME", "OPENAI_BASE_URL",
                // 对齐 OpenDesign 的 codex 白名单（chunk-5PWCTNQA.mjs:AGENT_CLI_ENV_KEYS）：
                // 只有 CODEX_API_KEY / OPENAI_API_KEY 两个 key 变量 —— ⛔ 不列 DEEPSEEK_API_KEY。
                // 走哪家 provider 由 ~/.codex/config.toml 的 [{@code [model_providers.*] env_key}
                // 决定；本机那条指向 OPENAI_API_KEY（真机 12s 出正文）。
                List.of("CODEX_API_KEY", "OPENAI_API_KEY"),
                // 内置兜底（实时拉取失败时才用）。真机 `codex debug models` 实测：当前模型族
                // 是 gpt-6.x / gpt-5.6.x，档位 low→ultra；老版本才有 none/minimal。
                // ⚠️ 这份清单是 codex 的**内置模型目录**，与当前 provider 无关：
                //   走 DeepSeek 时只有 deepseek-flash / deepseek-v4-pro 可用，
                //   选 gpt-6.x 会被上游拒绝（The supported API model names are ...）。
                List.of("gpt-6.1-sol", "gpt-6.1-terra", "gpt-6-luna",
                        "gpt-5.6-sol", "gpt-5.6-terra", "gpt-5.6-luna",
                        "gpt-5.5", "gpt-5.4", "o3", "o4-mini"),
                List.of("low", "medium", "high", "xhigh", "max", "ultra"),
                ReasoningStyle.CODEX_CONFIG,
                List.of("debug", "models"),
                "OpenAI 官方 CLI",
                "Codex CLI；不配置时模型/供应商读 ~/.codex/config.toml",
                // 续接：`codex exec resume <thread_id> ...` —— 必须紧跟 exec（anchor）
                List.of("resume", "{conversation}"),
                "thread.started.thread_id",
                "exec"),
        // opencode / pi：⛔ 不提供 API key 与 base URL（用户 2026-11-04 拍板）。
        // WHY：这两家的 key 变量名与接口地址都**随 provider 变**（pi 文档列了 20+ 家：
        //   Anthropic→ANTHROPIC_API_KEY、OpenAI→OPENAI_API_KEY、DeepSeek→DEEPSEEK_API_KEY…），
        //   base URL 更不是环境变量、只存在于各自配置文件（pi: models.json / opencode: opencode.json）。
        // ⇒ 写死任何一个名字都是「页面填了但不生效」，比不给框难查得多。
        // 对齐 OpenDesign 的白名单（chunk-5PWCTNQA.mjs）：opencode 只有 OPENCODE_BIN；
        //   pi 有 PI_BIN + PI_CODING_AGENT_DIR。
        // 凭据请在这两个 CLI 内自行登录/配置。
        new RuntimePreset("opencode", "opencode", "opencode", List.of("opencode"),
                "OPENCODE_BIN",
                List.of("run", "--format", "json", "{prompt}"),
                "opencode-jsonl",
                null, null,
                List.of(),
                List.of(),
                // opencode 的 reasoning 是**模型级 variant**，不是全局档位 ⇒ 这里不预置，
                // 由实时模型列表里的 reasoningOptions 决定（前端按模型渲染）。
                List.of(),
                ReasoningStyle.OPENCODE_VARIANT,
                List.of("models", "--verbose"),
                "开源编码代理",
                "opencode CLI；凭据与接口地址跟 provider 走，请在 opencode 内登录",
                // 续接：`opencode -s <sessionID>`（flag 追加末尾，位置待真机验证）
                List.of("-s", "{conversation}"),
                "step_start.sessionID",
                null),
        new RuntimePreset("pi", "pi", "pi", List.of("pi"),
                "PI_BIN",
                List.of("-p", "--mode", "json", "--no-session", "{prompt}"),
                "pi-jsonl",
                "PI_CODING_AGENT_DIR", null,
                // ⛔ 不提供 key 变量（同 opencode：变量名随 provider 变，见上方说明）。
                List.of(),
                List.of("anthropic/claude-sonnet-4-5", "anthropic/claude-opus-4-5",
                        "openai/gpt-5", "openai/o4-mini",
                        "google/gemini-2.5-pro", "google/gemini-2.5-flash"),
                List.of("off", "minimal", "low", "medium", "high", "xhigh"),
                ReasoningStyle.PI_THINKING,
                List.of("--list-models"),
                "极简编码代理",
                "pi coding agent；凭据跟 provider 走，请在 pi 内 /login"),
        // agy（Google Antigravity 官方 CLI）· 2026-11-26 真机实测：
        //   `agy --version` = 1.5.18；`agy models` 每行 modelId<TAB>Display Name（27 条）；
        //   `agy --effort low|medium|high|xhigh|max`、`--model <id>` 均由 `agy --help` 核实。
        // ⚠️ 成功分支的 stream-json 事件形状**未实测**（当前账号被 Eligibility check 拒绝），
        //   故 streamFormat 用容错的 "jsonl"，且解析不到正文时如实报「没有答案」——
        //   ⛔ 不要照猜补成功事件映射；拿到真实成功输出后再补。
        // ⚠️ agy 需要访问 Google：本机直连不通，子进程必须带代理（见 ExternalRuntimeSpec
        //   的 outboundProxyEnv，值来自应用设置，不硬编码端口）。
        new RuntimePreset("agy", "Antigravity CLI", "agy", List.of("agy"),
                "AGY_BIN",
                // [agy headless 权限 2026-12-01] 一次性 CLI 没有权限弹窗通道：不带这个 flag 时
                //   agy 会对工具调用 auto-deny（原文：headless mode cannot prompt for the "command"
                //   permission, so it was auto-denied）。harness 的 bypassPermissions 传导不到 CLI 内部层，
                //   必须在命令行落实（`agy --help`：Auto-approve all tool permission requests）。
                List.of("--dangerously-skip-permissions",
                        "-p", "{prompt}", "--output-format", "stream-json"),
                "jsonl",
                null, null,
                // CLI 侧认 GEMINI_API_KEY（与 ACP authMethods 的 gemini-api-key 同源）
                List.of("GEMINI_API_KEY"),
                // 2026-11-26 `agy models` 实测（按输出顺序）。未登录时该命令非 0 退出 ⇒
                // controller 回落这份内置列表。
                List.of("gemini-4-neon-high", "gemini-4-neon-xhigh", "gemini-4-neon-medium",
                        "gemini-4-neon-low", "gemini-4-carbon-medium", "gemini-4-carbon-high",
                        "gemini-4-carbon-low", "gemini-4-argon-medium", "gemini-4-argon-high",
                        "gemini-4-argon-low", "gemini-4-hydrogen-high", "gemini-4-hydrogen-xhigh",
                        "gemini-4-hydrogen-medium", "gemini-4-hydrogen-low",
                        "gemini-pro-orchestrator-neon", "gemini-pro-orchestrator",
                        "gemini-pro-orchestrator-argon", "gemini-3.8-flash-high",
                        "gemini-3.8-flash-medium", "gemini-3.8-flash-low",
                        "claude-opus-5-5-low", "claude-opus-5-5-medium", "claude-opus-5-5-high",
                        "claude-sonnet-5-5-low", "claude-sonnet-5-5-medium", "claude-sonnet-5-5-high",
                        "gpt-oss-120b-medium"),
                List.of("low", "medium", "high", "xhigh", "max"),
                ReasoningStyle.AGY_EFFORT,
                List.of("models"),
                "Google Antigravity 官方 CLI",
                "未配置时用 agy 自身的登录态；需要能访问 Google（走应用设置里的出站代理）",
                // 会话续接：`agy --conversation <id>`（`agy --help` 实测；--resume 是别名）；
                // id 取 init 事件的 conversation_id（2026-11-27 真机输出）。
                List.of("--conversation", "{conversation}"),
                "init.conversation_id",
                null)
    );

    public static List<RuntimePreset> presets() {
        return PRESETS;
    }

    public static RuntimePreset find(String runtime) {
        if (runtime == null) return null;
        for (RuntimePreset p : PRESETS) {
            if (p.runtime().equalsIgnoreCase(runtime.trim())) return p;
        }
        return null;
    }

    /** 已知的全部运行时 id（错误提示用）。 */
    public static String knownRuntimes() {
        StringBuilder sb = new StringBuilder();
        for (RuntimePreset p : PRESETS) {
            if (sb.length() > 0) sb.append(", ");
            sb.append(p.runtime());
        }
        return sb.toString();
    }

    /**
     * 探测本机装了哪些运行时。
     *
     * <p>默认只查文件是否存在（⛔ 不执行二进制 —— 执行会触发登录/副作用）。
     * 版本号与实时模型列表需要 {@code probeVersion}/{@code listModels} 显式调用。
     *
     * @param overrides runtime → 用户配置的覆盖值（自定义 bin 优先于 PATH 探测）
     * @return 每个预设的探测结果（顺序与 {@link #presets()} 一致）
     */
    public static List<Map<String, Object>> detect(Map<String, String> overrides) {
        List<Map<String, Object>> out = new ArrayList<>(PRESETS.size());
        for (RuntimePreset p : PRESETS) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("runtime", p.runtime());
            row.put("displayName", p.displayName());
            row.put("notes", p.notes());
            // 覆盖能力声明：前端据此决定哪一栏可编辑
            row.put("configDirEnv", p.configDirEnv());
            row.put("baseUrlEnv", p.baseUrlEnv());
            row.put("apiKeyEnvs", p.apiKeyEnvs());
            row.put("binEnv", p.binEnv());
            row.put("configurable", p.configurable());
            row.put("supportsReasoning", p.supportsReasoning());
            row.put("reasoningOptions", p.reasoningOptions());
            row.put("reasoningStyle", p.reasoningStyle().name());
            row.put("fallbackModels", p.fallbackModels());
            row.put("supportsModelList", !p.listModelsArgs().isEmpty());

            String customBin = overrides == null ? null : overrides.get(p.runtime());
            String resolved = null;
            if (customBin != null && !customBin.isBlank()) {
                resolved = ExternalRuntimeSpec.resolveExecutable(customBin.trim());
            }
            row.put("resolvedPath", resolved);
            row.put("customBinValid", customBin == null || customBin.isBlank() || resolved != null);
            if (resolved == null) {
                for (String candidate : candidatesOf(p)) {
                    resolved = ExternalRuntimeSpec.resolveExecutable(candidate);
                    if (resolved != null) break;
                }
            }
            row.put("available", resolved != null);
            row.put("resolvedPath", resolved);
            // 只看「进程环境里有没有这个变量」——页面配的 key 另算（configured 才权威）
            row.put("apiKeyPresent", p.apiKeyEnvs().isEmpty()
                    || p.apiKeyEnvs().stream().anyMatch(ExternalRuntimeCatalog::hasEnv));
            out.add(row);
        }
        return out;
    }

    /** 兼容入口：不带用户覆盖。 */
    public static List<Map<String, Object>> detect() {
        return detect(Map.of());
    }

    /** 按预设直接生成一个可委派的 agent 定义（供「没写 md 也能用」）。 */
    public static AgentDefinition.ExternalAgentDefinition toAgentDefinition(RuntimePreset p) {
        AgentDefinition.ExternalAgentDefinition.Builder b =
                AgentDefinition.ExternalAgentDefinition.builder(
                                p.runtime(), p.displayName() + "（外部运行时）", "userSettings", "")
                        .runtime(p.runtime())
                        .bin(p.bin())
                        .fallbackBins(p.fallbackBins())
                        .streamFormat(p.streamFormat())
                        .capabilities(new AgentDefinition.ExternalAgentDefinition.Capabilities(
                                true, false, false, 0));
        if (p.supportsPersistentStdin()) {
            // stdin 常驻：prompt 逐轮写帧，不占 argv ⇒ args 留空由预设提供，
            // promptVia=stdin 才不会被 builder 的「argv 必须含 {prompt}」校验拒绝。
            b.promptVia("stdin");
        } else {
            b.args(p.args()).promptVia("argv");
        }
        return b.build();
    }

    // ─────────────────── 推理强度 → argv 的策略表 ───────────────────
    // 为什么策略化（用户 2026-11-26）：每家 CLI 的拼法互不兼容，之前是 switch；改成
    // 「一个 style 一个策略实现 + 静态注册表」后，dispatcher 只查表、不再感知任何一家。
    // ⛔ 不进 Spring / 不做 SPI 扫描：注册表就是本类的静态 Map，新增一家 = 加一个实现类 + 一行注册。
    // ⛔ key 必须是枚举名（对外 JSON 的 reasoningStyle 字面量不变，前端零改动）。

    /** 一种推理强度拼法的策略。 */
    interface ReasoningArgStrategy {
        /** @param effort 已校验过的档位 id（非空、形如标识符） */
        List<String> args(String effort);
    }

    /** claude：不支持推理强度 ⇒ 任何档位都不追加（⛔ 不能塞一个它静默忽略的值）。 */
    private static final class NoneStrategy implements ReasoningArgStrategy {
        @Override public List<String> args(String effort) {
            return List.of();
        }
    }

    /** codex：{@code -c model_reasoning_effort="x"} —— ⛔ 引号是参数的一部分，必须逐字保留。 */
    private static final class CodexConfigStrategy implements ReasoningArgStrategy {
        @Override public List<String> args(String effort) {
            // ⭐ 2026-11-28 对齐 OpenDesign：只设 model_reasoning_effort 时 reasoning token
            //   照计但 **流里不出 reasoning item**（思考恒空）。必须同时开 summary。
            // ⚠️ OpenDesign 还有「按模型 clamp 档位」（5.2+ minimal→low / 5.1 xhigh→high /
            //   codex-mini 固定 medium）—— 那依赖它自己的模型能力表；我们的模型目录
            //   （gpt-6.x / gpt-5.6）与它不同，照抄版本号会错配，故未实现，待真实模型表验证。
            return List.of(
                    "-c", "model_reasoning_effort=\"" + effort + "\"",
                    "-c", "model_reasoning_summary=\"detailed\"");
        }
    }

    /** pi：{@code --thinking <id>}。 */
    private static final class PiThinkingStrategy implements ReasoningArgStrategy {
        @Override public List<String> args(String effort) {
            return List.of("--thinking", effort);
        }
    }

    /** opencode：{@code --variant <id>}（按模型的 variant）。 */
    private static final class OpencodeVariantStrategy implements ReasoningArgStrategy {
        @Override public List<String> args(String effort) {
            return List.of("--variant", effort);
        }
    }

    /** agy：{@code --effort <id>}。 */
    private static final class AgyEffortStrategy implements ReasoningArgStrategy {
        @Override public List<String> args(String effort) {
            return List.of("--effort", effort);
        }
    }

    /** 注册表 · key = {@link ReasoningStyle#name()}（= 对外 JSON 字面量）。 */
    private static final Map<String, ReasoningArgStrategy> REASONING_ARG_STRATEGIES = Map.of(
            ReasoningStyle.NONE.name(), new NoneStrategy(),
            ReasoningStyle.CODEX_CONFIG.name(), new CodexConfigStrategy(),
            ReasoningStyle.PI_THINKING.name(), new PiThinkingStrategy(),
            ReasoningStyle.OPENCODE_VARIANT.name(), new OpencodeVariantStrategy(),
            ReasoningStyle.AGY_EFFORT.name(), new AgyEffortStrategy());

    /**
     * 把用户选的推理强度拼进 argv（照 OpenDesign 各 agent def 的真实形态）。
     *
     * <p>⛔ 三种写法不能混：写错一个参数 CLI 会**静默忽略**（不是报错），
     * 用户会以为「设了 high 但没效果」。
     *
     * @param preset    运行时预设
     * @param reasoning 用户选的档位 id（"default"/空 ⇒ 不追加任何参数）
     * @return 要追加的 argv 片段；不支持或无选择时为空
     */
    public static List<String> reasoningArgs(RuntimePreset preset, String reasoning) {
        if (preset == null || reasoning == null) return List.of();
        String r = reasoning.trim();
        if (r.isEmpty() || "default".equalsIgnoreCase(r)) return List.of();
        if (preset.reasoningStyle() == ReasoningStyle.NONE) return List.of();
        // ⚠️ 不校验「是否在 preset.reasoningOptions 里」：codex 的档位是**按模型**给的
        //    （gpt-6-luna 到 max、gpt-6.1-sol 到 ultra），全局表只是兜底展示。
        //    在这里拦会让用户选中的 max/ultra 静默不生效。
        if (!r.matches("^[A-Za-z][A-Za-z0-9_-]{0,31}$")) return List.of();
        // dispatcher 只查表：不认识 style（理论上不可能，枚举封闭）⇒ 不追加，保持旧 switch 的保底语义
        ReasoningArgStrategy strategy = REASONING_ARG_STRATEGIES.get(preset.reasoningStyle().name());
        return strategy == null ? List.of() : strategy.args(r);
    }

    /**
     * 把用户选的模型拼进 argv。
     *
     * <p>各家的标志不同：claude/codex/pi 都是 {@code --model}，opencode 是 {@code -m}。
     * 用预设里的 args 模板无法表达（模型可选），所以单独提供。
     */
    public static List<String> modelArgs(RuntimePreset preset, String model) {
        if (preset == null || model == null) return List.of();
        String m = model.trim();
        if (m.isEmpty() || "default".equalsIgnoreCase(m)) return List.of();
        return switch (preset.runtime()) {
            case "opencode" -> List.of("-m", m);
            case "pi" -> List.of("--model", m);
            default -> List.of("--model", m);
        };
    }

    private static List<String> candidatesOf(RuntimePreset p) {
        List<String> c = new ArrayList<>();
        if (p.bin() != null) c.add(p.bin());
        c.addAll(p.fallbackBins());
        c.add(p.runtime());
        return c;
    }

    private static boolean hasEnv(String key) {
        if (key == null) return false;
        String v = System.getenv(key);
        return v != null && !v.isBlank();
    }

    private ExternalRuntimeCatalog() {
    }
}
