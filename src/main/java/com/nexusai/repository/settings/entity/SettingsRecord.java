package com.nexusai.repository.settings.entity;

import com.mybatisflex.annotation.Id;
import com.mybatisflex.annotation.Table;

@Table("settings")
public class SettingsRecord {
    @Id private Integer id;          // always 1 (singleton)
    private String theme;

    // ── 知识库域字段已于 2026-11-05 全部迁出 ──
    //   ⭐ 用户裁定「8 个 kb_* 全部搬到 kb_config，settings 一个不留」。
    //   原列（V273 已 DROP）：
    //     kb_embedding_model_id / kb_rerank_model_id / kb_retriever_engine /
    //     default_storage_backend_id / kb_memory_{enabled,write_mode,max_items,interest_threshold}
    //   ⇒ 读写一律走 {@code com.nexusai.kb.config.KbConfigService}。
    //   ⚠️ 不要在实体里保留「看起来还有」的同名字段 —— Flex 会把它们再写回 SELECT 列表，
    //      列已删除 ⇒ 每次查 settings 都报 no such column。

    /** 子代理外部运行时默认值（V259）。 */
    private String subagentDefaultRuntime;
    /**
     * 后台向量化并发上限的<b>全局默认</b> · V292 列 {@code model_max_concurrency}。
     *
     * <p>对齐源站系统设置 {@code model.max_concurrency}：模型未单独配置
     * {@code models.max_concurrency}（null/0）时用这个值；null/≤0 再回落常量 32。
     * 只作用于后台任务（文档入库 / 图片向量化），交互式问答不受影响。
     */
    private Integer modelMaxConcurrency;

    /**
     * [V302] 计划审批卡是否显示「批准并清空上下文执行」· 列 {@code show_clear_context_on_plan_accept}。
     *
     * <p>对齐 CC {@code showClearContextOnPlanAccept}：null/0 = 关闭（审批卡只显示保留上下文）。
     */
    private Boolean showClearContextOnPlanAccept;

    /**
     * [V321 peer-settings] 跨会话入站策略 · 列 {@code cross_session_inbound}（TEXT，可空）。
     *
     * <p>值域：{@code accept} / {@code hold} / {@code refuse}；{@code NULL} = 未显式配置 →
     * 运行时按「自动（按双方权限模式判定）」处理，不默认 accept。
     * 前端「设置 · 权限与协作」写；消费侧按当前读取解析，不缓存/不 Bean 构造冻结。
     *
     * <p>命名：MyBatis-Flex camelCase→snake 精确映射（crossSessionInbound → cross_session_inbound）。
     */
    private String crossSessionInbound;

    /**
     * [V333] AskUserQuestion 的 AFK 超时档位 · 列 {@code ask_user_afk_timeout}（TEXT，可空）。
     *
     * <p>值域对齐 CC settings {@code askUserQuestionTimeout}：{@code never} / {@code 60s} /
     * {@code 5m} / {@code 10m}；NULL / 空 / 其它值一律按 {@code never}（默认关闭，不自动继续）处理。
     * 只影响前端权限卡的倒计时，后端不设 deadline（详见 V333 迁移头注释）。
     */
    private String askUserAfkTimeout;

    /**
     * [V334] 权限中继总闸 · 列 {@code channels_permission_relay_enabled}（INTEGER，可空）。
     *
     * <p>对齐 CC {@code isChannelPermissionRelayEnabled()}（tengu_harbor_permissions）。
     * null = 未配置 → 默认<b>开</b>（用户 2026-11-22 裁定）；0 = 显式关。
     * ⚠️ 与 {@code channelsEnabled} 一起只是「允许」，真正推送还要求本会话已绑定渠道。
     */
    private Boolean channelsPermissionRelayEnabled;

    /**
     * 入库流水线六池并发配置 · V293 列 {@code ingest_concurrency_config}（TEXT）。
     *
     * <p>存 JSON 文本：{@code {"parse":8,"postprocess":2,"enrichment":12,"wiki":8,
     * "maintenance":4,"shared":6,"maxTasksPerTick":5}}；null/空 = 未配置 → 回落
     * {@code nexusai.knowledge.ingest.*}（yml）。
     *
     * <p>读写统一走 {@code /api/v1/settings/ingest-concurrency}（GET/PUT）；PUT 由
     * {@code KbIngestWorker#applyConcurrency} 热调池。⛔ 不塞进 SettingsDto：那是
     * 用户全局偏好的扁平 DTO，这里是一份有独立契约的能力配置（同 kb-models 端点的取舍）。
     *
     * <p>命名：MyBatis-Flex camelCase→snake 精确映射（ingestConcurrencyConfig →
     * ingest_concurrency_config）。
     */
    private String ingestConcurrencyConfig;

    /**
     * [V295] MCP 启动预取全局总闸（1 = 应用启动时自动连接 enabled && auto_start 的 server）。
     *
     * <p>DB 优先、yml {@code nexusai.mcp.prefetch-on-startup} 兜底；新建行默认 1。
     * 单条 server 的自启由 {@code mcp_servers.auto_start} 控制，本列只是总闸。
     */
    private Boolean mcpPrefetchOnStartup;

    /**
     * [V298] LLM 出站 HTTP 代理（V298 建列 {@code http_proxy} TEXT）。
     *
     * <p>形如 {@code http://127.0.0.1:7897}（也接受裸 {@code host:port}）；null/空 = 未配置。
     * 只给 LLM 出站用（ChatGPT 登录 + 对话），消费链 = {@code OutboundProxy.endpoint()}
     * 的 DB 读源（由 {@code SettingsService} 的 {@code @PostConstruct} 安装）。
     *
     * <p>⛔ 与 WebSearch / WebFetch 的 {@code proxy} 列（V37）是<b>两条独立通道</b>：
     * web 侧只读 {@code settings.proxy}，本列对 web 不可见；改本列不会影响 websearch。
     *
     * <p>命名：MyBatis-Flex camelCase→snake 精确映射（httpProxy → http_proxy）。
     */
    private String httpProxy;

    /** 外部子代理总开关（V259）。 */
    private Boolean subagentExternalEnabled;

    private String fontSize;
    private String accent;
    private Boolean animationsEnabled;
    // [FN2] 字段改名 xxxModelId → xxxModelName（V28 RENAME 同步改列 *_model_id → *_model_name）：
    //   settings 存全名/裸名（providerName/modelName 或裸名），全名反查唯一路径。
    private String mainModelName;
    private String fastModelName;
    // [W2-2] 档位模型四字段（V25 建列 weak_model_id/medium_model_id/strong_model_id/subagent_model_id）
    //   CC 语义：weak=defaultHaiku（model.ts:131-138）、medium=defaultSonnet（model.ts:119-128）、
    //   strong=defaultOpus（model.ts:105-116）、subagent=CLAUDE_CODE_SUBAGENT_MODEL DB 承载（agent.ts:43-45）。
    private String weakModelName;
    private String mediumModelName;
    private String strongModelName;
    private String subagentModelName;
    // [W3-1] 自动压缩窗口（V25 建列 auto_compact_window；CC 语义 = autoCompact.ts:40-42
    //   CLAUDE_CODE_AUTO_COMPACT_WINDOW env 的 DB 承载：数字窗口，null = 未配置不参与收窄）
    private Integer autoCompactWindow;
    // ⚠️ 2026-11-12 删除 maxOutputTokens 字段：V285 已 DROP 该列。
    //   输出上限唯一入口 = models.max_tokens（模型配置页「生成参数 · max tokens」）。
    // [F4] fallback 模型名（V27 原建列 fallback_model_id，V28 RENAME → fallback_model_name；
    //   FALLBACK_MODEL_ID env → settings 迁移）。
    //   CC 无此 env（withRetry.ts:337-351 按调用传入 options.fallbackModel），Java 原以 env 提供
    //   默认值属自建（ApiErrors.java:156-162）；未配置（null/blank）→ null → 529 快速失败不降级。
    private String fallbackModelName;
    // [TN1] 多模态/TTS/ASR 档位模型名（V28 建列 multimodal_model_name/tts_model_name/asr_model_name，
    //   用户拍板 B：tts/asr 分开承载；[FN2] 存全名/裸名，全名反查唯一路径）。
    //   使用先不使用：仅 settings 层接线（可配置可读取），LLM 多模态/TTS/ASR 调用未接线不上发。
    private String multimodalModelName;
    private String ttsModelName;
    private String asrModelName;
    // [V340 模型档位 · 向量/重排] 知识库检索专用模型档位（V340 建列
    //   embedding_model_name / rerank_model_name；存全名/裸名，可空）。
    //   消费链：KbConfigService.readEmbeddingModelId/readRerankModelId ——
    //   档位(本二列) → kb_config 显式值 → autoPick(同类型首个启用模型)。
    //   ⛔ 一键配置（APPLY_ALL）不覆盖这两档（专用模型，误绑 = 检索不可用）。
    private String embeddingModelName;
    private String rerankModelName;
    // [C-05] auto 记忆目录路径（V34 建列 auto_memory_directory；OPD-CM5-C-05 拍板）
    //   autoMemoryDirectory 存 DB setting，前端"模型配置页-环境配置"可配置，对齐 CC 给默认值
    //   （未配置 null → AutoMemPaths per-project 默认计算）。读链 AutoMemPaths.
    //   readAutoMemoryDirectorySetting DB 列优先 → settings 文件回落。
    private String autoMemoryDirectory;
    // [C-05] auto 记忆总开关（V34 建列 auto_memory_enabled；OPD-CM5-C-05 拍板）
    //   autoMemoryEnabled 也存 DB + 前端，仅自动记忆打开才能配置路径（联动，前端控制）。
    //   未配置 null → 对齐 CC 默认（isAutoMemoryEnabled 5 级链末位默认 true）。
    private Boolean autoMemoryEnabled;
    // [V56 autoDream DB 主控 · 用户 2026-08-30 拍板] auto-dream 总开关（V56 建列
    //   auto_dream_enabled；CC original: settings.autoDreamEnabled（autoDream/config.ts:14））
    //   统一走 DB 表列主控 + 默认开 + 弃用 settings.json 文件承载（不再读/写 autoDreamEnabled
    //   文件键）。null = 未配置 → 门控回落默认 true（AutoDreamConsolidator.
    //   isAutoDreamEnabledBySettingsOrEnv）。
    //   命名：autoDreamEnabled 大写 D 映射 auto_dream_enabled（MyBatis-Flex camelCase→snake，
    //   同 V34 autoMemoryEnabled → auto_memory_enabled 先例）。
    private Boolean autoDreamEnabled;
    // [websearch-ccalign V37] WebSearch 配置入 DB（用户 2026-08-23 拍板 改动5 · 配置统一入 DB settings）：
    //   4 列全部由 WebSearchTool 读链消费（前端可配置），不再用 @Value 配置文件。
    //   websearch_engine ↔ websearchEngine：引擎选择（anysearch / duckduckgo），缺省 "anysearch"（Java 端兜底）。
    //   api_key ↔ apiKey：WebSearch 引擎通用 API key（websearch_engine 判断走哪个引擎；anysearch 作
    //     Bearer 认证；空 → WebSearchTool 内置默认 as_sk_a95d63d2e77de587a95b88dd9e0de48b 兜底）。
    //   proxy ↔ proxy：WebSearch 引擎通用 HTTP 代理（String host:port；空 → 直连）。
    //   websearch_use_small_model ↔ websearchUseSmallModel：对齐 CC tengu_plum_vx3 flag
    //     （WebSearchTool.ts:262-265）——true → 注释模型走 fast 档（getSmallFastModel），
    //     false/缺省 → 走主循环模型（mainLoopModel）。null = 缺省 false。
    //     [R1 返工] 字段为 websearchUseSmallModel（小写 s）：MyBatis-Flex camelCase→snake 转换
    //     websearchUseSmallModel → websearch_use_small_model 精确匹配 V37 列；若写成 webSearchUseSmallModel
    //     会映射到 web_search_use_small_model（列不存在 → select/update 列错位）。
    private String websearchEngine;
    private String apiKey;
    private String proxy;
    private Boolean websearchUseSmallModel;
    // [websearch-resid R-B] websearch_base_url ↔ websearchBaseUrl：anysearch API base URL（V38）。
    //   空 → WebSearchTool 读链兜底 AnySearchEngine.DEFAULT_BASE_URL（AnySearchEngine.java:44）。
    private String websearchBaseUrl;
    // [websearch-domaincheck V39] websearch_domain_check_url ↔ websearchDomainCheckUrl：域预检端点
    //   （用户 2026-08-23 拍板「api.anthropic.com 不要预检 预检google」）。空 → WebFetchTool 读链
    //   resolveSecurity 跳过预检（skipDomainCheck=true）；配了 → 预检该端点。命名小写 s 的
    //   websearchDomainCheckUrl——MyBatis-Flex camelCase→snake 精确映射 websearch_domain_check_url，
    //   同 :60-62 教训（webSearchDomainCheckUrl 会映射到 web_search_domain_check_url，列不存在）。
    private String websearchDomainCheckUrl;
    // [V102] webfetch_engine ↔ webfetchEngine：WebFetch 抓取引擎（null/空/builtin → 内置本地抓取；
    //   deepseek → DeepSeek POST /v1/tools/fetch，服务端抓取返回 Markdown）。命名小写 w 与 V37 家族一致
    //   （webfetchEngine → webfetch_engine 精确映射，避免 We... 大写映射到不存在的 webfetch_engine 变体）。
    private String webfetchEngine;
    // [V103] market_admin_enabled ↔ marketAdminEnabled：市场管理员模式（默认关）。
    //   true → 设置页显示「市场管理」（全量清单/版本历史/回滚）；false/null → 隐藏。
    //   上架能力不受此开关影响（市场弹窗「＋ 添加」所有人可用，用户裁定 2026-10-21）。
    private Boolean marketAdminEnabled;
    // [agent-swarms-setting V42] agent_swarms_enabled ↔ agentSwarmsEnabled：前端「环境配置」Agent Swarms
    //   开关（设置页开关 → TaskSystemConfig.isAgentSwarmsEnabled() 判定链 OR settings）。
    //   命名：MyBatis-Flex camelCase→snake 精确映射 agentSwarmsEnabled → agent_swarms_enabled
    //   （同 websearchUseSmallModel 小写 s 教训 :60-62 —— S 大写会映射错列）。
    private Boolean agentSwarmsEnabled;
    // [V44] permission_mode ↔ permissionMode：全局默认权限模式（settings 单例行）。
    //   CC original: settings.permissions.defaultMode（permissionSetup.ts:743-771）· 对齐
    //   V34 auto_memory_directory 列范式。null = 未配置 → 回落磁盘 settings.json defaultMode。
    //   命名：MyBatis-Flex camelCase→snake 精确映射 permissionMode → permission_mode
    //   （'mode' 全小写，无大小写边界风险；同 agentSwarmsEnabled S 大写教训反向先例）。
    private String permissionMode;
    // [V45] classifier_model ↔ classifierModel：Yolo 权限分类器模型（DB settings，前端可配置）。
    //   CC original: tengu_auto_mode_config.model（yoloClassifier.ts:1354-1356）/ getClassifierModel()
    //   （yoloClassifier.ts:1345-1361）。null/空白 = 未配置 → YoloClassifierImpl 兜底主循环模型
    //   （resolveFastModelName，Java getMainLoopModel 近似）。
    //   命名：classifierModel 大写 M 映射 classifier_model（正确 snake；同 websearchUseSmallModel
    //   小写 s 教训 :60-62 反向先例——classifierModel → classifier_model 精确匹配 V45 列）。
    private String classifierModel;
    // [V52 token-compact-fix B1-1] 压缩配置 12 列（settings 单行多列；全部可空，
    //   null = 回落 CC 原判定链 env/FeatureFlags/硬编码默认）。各列 CC original：
    //   auto_compact_enabled ↔ autoCompactEnabled：CC 全局配置默认 true（config.ts:594，
    //     消费于 autoCompact.ts:157）。null = 回落默认 true。
    //   reactive_compact_enabled ↔ reactiveCompactEnabled：CC isReactiveCompactEnabled
    //     （reactiveCompact.ts:43-44，内部含 DISABLE_COMPACT 检查）。null = 回落 FeatureFlags。
    //   context_collapse_enabled ↔ contextCollapseEnabled：CC isContextCollapseEnabled
    //     （contextCollapse/index.ts:45）。null = 回落 FeatureFlags.contextCollapse()。
    //   history_snip_enabled ↔ historySnipEnabled：CC feature('HISTORY_SNIP')（query.ts:115）
    //     + snipCompactIfNeeded 门控（query.ts:401-405）。null = 回落 ctx.featureFlags().historySnip()。
    //   sm_session_memory_enabled ↔ smSessionMemoryEnabled：CC tengu_session_memory flag
    //     （sessionMemoryCompact.ts:410-413）。null = 回落 false。
    //   sm_compact_enabled ↔ smCompactEnabled：CC tengu_sm_compact flag
    //     （sessionMemoryCompact.ts:414-416）。null = 回落 false。
    //   cached_microcompact_enabled ↔ cachedMicrocompactEnabled：CC 缓存微压缩路径
    //     （microCompact.ts:296-302）。[R5] CC 外部构建 DCE 恒关——null = 回落 false（不启用）。
    //   time_based_mc_enabled ↔ timeBasedMcEnabled：CC TimeBasedMCConfig.enabled 主开关
    //     （timeBasedMCConfig.ts:19-27，GrowthBook tengu_slate_heron；默认 false）。
    //   time_based_mc_gap_minutes ↔ timeBasedMcGapMinutes：CC gapThresholdMinutes
    //     （timeBasedMCConfig.ts:22-25，默认 60）。
    //   time_based_mc_keep_recent ↔ timeBasedMcKeepRecent：CC keepRecent
    //     （timeBasedMCConfig.ts:26-27，默认 5）。
    //   disable_compact ↔ disableCompact：CC DISABLE_COMPACT 一票否决（autoCompact.ts:148/:253、
    //     reactiveCompact.ts:44、compact/index.ts:9）。env 仍优先；DB 列 = env 的 DB 承载。
    //   disable_auto_compact ↔ disableAutoCompact：CC DISABLE_AUTO_COMPACT（autoCompact.ts:152，
    //     保留手动 /compact）。env 仍优先；DB 列 = env 的 DB 承载。
    //   命名：MyBatis-Flex camelCase→snake 精确映射（timeBasedMcXxx → time_based_mc_xxx，
    //   'Mc' 大 M 小 c；同 websearchUseSmallModel 小写 s 教训反向先例）。
    private Boolean autoCompactEnabled;
    private Boolean reactiveCompactEnabled;
    private Boolean contextCollapseEnabled;
    private Boolean historySnipEnabled;
    private Boolean smSessionMemoryEnabled;
    private Boolean smCompactEnabled;
    private Boolean cachedMicrocompactEnabled;
    private Boolean timeBasedMcEnabled;
    private Integer timeBasedMcGapMinutes;
    private Integer timeBasedMcKeepRecent;
    private Boolean disableCompact;
    private Boolean disableAutoCompact;
    // [V54 token-compact-fix B1-1 续] 压缩数值 11 列（settings 单行多列；全部 INTEGER 可空，
    //   null = 回落 CC 硬编码默认，不加 DEFAULT 与 V52 一致）。各列 CC original：
    //   cached_microcompact_trigger_threshold ↔ cachedMicrocompactTriggerThreshold：CC
    //     TRIGGER_THRESHOLD（cachedMicrocompact.ts:19，默认 10）。
    //   cached_microcompact_keep_recent ↔ cachedMicrocompactKeepRecent：CC KEEP_RECENT
    //     （cachedMicrocompact.ts:20，默认 5）。
    //   sm_min_tokens ↔ smMinTokens：CC SessionMemoryCompactConfig.minTokens
    //     （sessionMemoryCompact.ts:57-61，默认 10000）。
    //   sm_min_text_block_messages ↔ smMinTextBlockMessages：CC minTextBlockMessages
    //     （sessionMemoryCompact.ts:59，默认 5）。
    //   sm_max_tokens ↔ smMaxTokens：CC maxTokens（sessionMemoryCompact.ts:60，默认 40000）。
    //   sm_minimum_message_tokens_to_init ↔ smMinimumMessageTokensToInit：CC
    //     minimumMessageTokensToInit（sessionMemoryUtils.ts:33，默认 10000）。
    //   sm_minimum_tokens_between_update ↔ smMinimumTokensBetweenUpdate：CC
    //     minimumTokensBetweenUpdate（sessionMemoryUtils.ts:34，默认 5000）。
    //   sm_tool_calls_between_updates ↔ smToolCallsBetweenUpdates：CC toolCallsBetweenUpdates
    //     （sessionMemoryUtils.ts:35，默认 3）。
    //   max_consecutive_autocompact_failures ↔ maxConsecutiveAutocompactFailures：CC
    //     MAX_CONSECUTIVE_AUTOCOMPACT_FAILURES（autoCompact.ts:70，默认 3）。
    //   max_ptl_retries ↔ maxPtlRetries：CC MAX_PTL_RETRIES（compact.ts:227，默认 3）。
    //   max_compact_streaming_retries ↔ maxCompactStreamingRetries：CC
    //     MAX_COMPACT_STREAMING_RETRIES（compact.ts:131，默认 2）。
    //   命名：MyBatis-Flex camelCase→snake 精确映射（cachedMicrocompactXxx → cached_microcompact_xxx，
    //   smMinTokens → sm_min_tokens，maxPtlRetries → max_ptl_retries；同 V52 教训反向先例）。
    private Integer cachedMicrocompactTriggerThreshold;
    private Integer cachedMicrocompactKeepRecent;
    private Integer smMinTokens;
    private Integer smMinTextBlockMessages;
    private Integer smMaxTokens;
    private Integer smMinimumMessageTokensToInit;
    private Integer smMinimumTokensBetweenUpdate;
    private Integer smToolCallsBetweenUpdates;
    private Integer maxConsecutiveAutocompactFailures;
    private Integer maxPtlRetries;
    private Integer maxCompactStreamingRetries;
    // [V55 fix-transcript-nudge · snip-nudge-percent 2026-09-13] snip_nudge_threshold ↔
    //   snipNudgeThreshold：snip nudge 阈值，语义 = 「上下文剩余百分比」，值域 1..100
    //   （旧「消息数」语义及其窗口自适应档位已删除；列名的历史来源是 CC
    //   SNIP_NUDGE_THRESHOLD（snipCompact.ts:11，消息数语义），该 CC 原判定已改由剩余百分比承担）。
    //   null = 未配置 → 消费点回落默认 30%（SnipCompactor.SNIP_NUDGE_DEFAULT_REMAINING_PERCENT）；
    //   越界（0/负/>100，含旧语义存量值）→ 读侧回落 30% + WARN，写侧 ValidationException（400）。
    //   关闭 nudge 请用 history_snip_enabled（0 按非法处理，防旧语义静默翻转行为）。
    //   命名：snipNudgeThreshold 大写 T 映射 snip_nudge_threshold
    //   （MyBatis-Flex camelCase→snake 精确映射，同 V45 classifierModel 大写 M 反向先例）。
    private Integer snipNudgeThreshold;
    // [prompt-align G0-02 V56] 提示词对齐门控 11 列（settings 单行多列；全部可空，
    //   null = 回落 CC 原判定链 env/FeatureFlags/硬编码默认/既有判定类）。各列 CC original
    //   （Open-ClaudeCode 真源，行号以 worktree HEAD 6fe89de61 锚定，grep -n 复验）：
    //   task_reminder_enabled ↔ taskReminderEnabled：CC isTodoV2Enabled()
    //     （utils/tasks.ts:133-139）决定 Task V2 工具集启用 → task_reminder 系统提示附件注入门
    //     （utils/messages.ts:3680-3698）。null = 回落 TaskSystemConfig.isTodoV2Enabled()
    //     （经 MDC isInteractive 会话感知，决策 #65；保留现状不迁移，DocReflect R2）。
    //   system_prompt_boundary_enabled ↔ systemPromptBoundaryEnabled：CC
    //     constants/prompts.ts:572-573（BOUNDARY MARKER @572 + shouldUseGlobalCacheScope
    //     门 @573）+ utils/betas.ts:227-233。null = 回落 GlobalCacheScope.shouldUseGlobalCacheScope()。
    //   proactive_enabled ↔ proactiveEnabled：CC utils/systemPrompt.ts:105
    //     (feature('PROACTIVE') || feature('KAIROS')) && isProactiveActive。null = 回落 false。
    //   coordinator_mode_enabled ↔ coordinatorModeEnabled：CC utils/systemPrompt.ts:63-65
    //     feature('COORDINATOR_MODE') && CLAUDE_CODE_COORDINATOR_MODE。null = 回落
    //     CoordinatorMode.isCoordinatorMode()。
    //   skill_search_intent_enabled ↔ skillSearchIntentEnabled：CC
    //     services/skillSearch/intentNormalize.ts:80 SKILL_SEARCH_INTENT_ENABLED==='1'。
    //     null = 回落 env（默认关）。
    //   scratchpad_enabled ↔ scratchpadEnabled：CC constants/prompts.ts:797-819
    //     isScratchpadEnabled()。Java 无 Statsig 门 → null = 回落 false。
    //   frc_enabled ↔ frcEnabled：CC constants/prompts.ts:821-839
    //     feature('CACHED_MICROCOMPACT') && getCachedMCConfigForFRC。null = 回落 false。
    //   agent_main_thread_enabled ↔ agentMainThreadEnabled：CC utils/systemPrompt.ts:77-83
    //     mainThreadAgentDefinition 分支。null = 回落 false。
    //   verify_plan_reminder_enabled ↔ verifyPlanReminderEnabled：CC utils/messages.ts:4240-4251
    //     case 'verify_plan_reminder'。null = 回落 false。
    //   language ↔ language：CC constants/prompts.ts:142-149 getLanguageSection。null = 不注入。
    //   output_style ↔ outputStyle：CC constants/prompts.ts:151-158 getOutputStyleSection。
    //     null = 不注入。
    //   命名：MyBatis-Flex camelCase→snake 精确映射（skillSearchIntentEnabled →
    //   skill_search_intent_enabled、agentMainThreadEnabled → agent_main_thread_enabled；
    //   同 websearchUseSmallModel 小写 s 教训反向先例）。
    private Boolean taskReminderEnabled;
    private Boolean systemPromptBoundaryEnabled;
    private Boolean proactiveEnabled;
    private Boolean coordinatorModeEnabled;
    private Boolean skillSearchIntentEnabled;
    private Boolean scratchpadEnabled;
    private Boolean frcEnabled;
    private Boolean agentMainThreadEnabled;
    private Boolean verifyPlanReminderEnabled;
    private String language;
    private String outputStyle;
    // [V61 插件配置 DB 化 · 2026-09-01 用户拍板] 插件双读配置（settings 单行多列；可空，
    //   null = 未配置回落原判定链，与 V60 一致）：
    //   enabled_plugins ↔ enabledPlugins：插件启停映射 Map<String,Boolean> 的 JSON 文本
    //     （TEXT 列，前端插件管理页写入）。null = 未配置 → InstalledPluginsManager 读链回落
    //     ConfigStorage（settings.json）→ 最后 CC settings（~/.claude/settings.json）双读
    //     （nexusai 优先 + 同 name nexusai 赢）。
    //   plugin_claude_fallback ↔ pluginClaudeFallback：插件双读开关（INTEGER 0/1）。true =
    //     enabledPlugins/installed 合并 nexusai + CC（~/.claude settings/plugins 兜底）；false =
    //     只读 nexusai 不回落实 CC。null = 未配置回落默认 true（原 yml
    //     nexusai.feature.plugin-claude-fallback:true 语义迁移 DB）。
    //   命名：MyBatis-Flex camelCase→snake 精确映射（enabledPlugins → enabled_plugins、
    //   pluginClaudeFallback → plugin_claude_fallback；同 websearchUseSmallModel 小写 s 教训）。
    private String enabledPlugins;
    private Boolean pluginClaudeFallback;

    // [provider-custom-headers V72] 自定义请求 header 的运行时占位符总开关（V72 建列
    //   allow_dynamic_header_values INTEGER 0/1；规范 §6.6 D6）。
    //   语义：true = provider 自定义 header 值里的 ${session_id} 按请求展开为真会话 ID；
    //   false = 不展开，占位符落兜底常量 DynamicHeaderExpander.STATIC_FALLBACK（nexusai-static）。
    //   默认开（null 也视为开）：provider 表单里配完 ${session_id} 即刻生效，无需再进设置；
    //   关闭时也不丢弃该 header（nexusai 有约 20 条辅助 LLM 调用拿不到 sessionId，
    //   丢弃会让它们对 opencode 静默 400 → 标题/摘要/视觉等功能无声失效）。
    //   与参考实现 qwen-code 的 outboundCorrelation.allowDynamicHeaderValues 对齐，但
    //   **有意分歧：本仓默认开、它默认关** —— gate-off 在本仓只可能是用户主动关闭，
    //   故默认值取「开」才符合「配了就生效」的预期。
    //   命名：MyBatis-Flex camelCase→snake 精确映射（allowDynamicHeaderValues →
    //   allow_dynamic_header_values；同 autoDreamEnabled → auto_dream_enabled 先例）。
    private Boolean allowDynamicHeaderValues;

    // [V100 stream-idle-watchdog] 流空闲超时毫秒（V100 建列 stream_idle_timeout_ms INTEGER；对齐 CC
    //   CLAUDE_STREAM_IDLE_TIMEOUT_MS 的 DB 承载，前端「设置→通用」页可配）。
    //   语义：null/<=0 = 未配置 → 回落 env/默认 300000；有效下限 300000（对齐 CC 原样）。
    //   命名：MyBatis-Flex camelCase→snake 精确映射（streamIdleTimeoutMs -> stream_idle_timeout_ms；
    //   同 autoMemoryEnabled -> auto_memory_enabled 先例）。
    private Integer streamIdleTimeoutMs;

    // [V254 外部渠道] 外部渠道（channel）总开关（V254 建列 channels_enabled INTEGER 0/1）。
    //   语义：true = 允许 MCP channel server 注册入站通知 handler
    //   （ChannelNotificationGate 门序[2] runtime，CC original: isChannelsEnabled() /
    //   GrowthBook 'tengu_harbor'）；false = 关闭，通道消息不进来。
    //   null = 未配置 → 回落 yml `nexusai.mcp.channels-enabled`（默认 false，fail-closed）。
    //   ⛔ 不做 provider 门序（用户裁定 2026-11-03「第三方模型肯定放行不能拦截」）：
    //   与 CC 的 `channels are not available on third-party providers` **有意分歧**，
    //   见 ChannelNotificationGate 门序说明（该门序在本仓不存在，不是漏做）。
    //   命名：MyBatis-Flex camelCase→snake 精确映射（channelsEnabled -> channels_enabled；
    //   同 autoMemoryEnabled -> auto_memory_enabled 先例）。
    private Boolean channelsEnabled;

    // [V258 goal-checkin] 目标 check-in 间隔（V258 建列 goal_checkin_minutes INTEGER）。
    //   对齐 CC claude.exe v2.1.318 的 `CLAUDE_CODE_GOAL_CHECKIN_MINUTES`（默认 30 分钟）——
    //   CC 是 CLI 从 env 读，本仓是 Web 应用改成「设置→高级」配置项（用户 2026-11-04 拍板）。
    //   语义：目标因后台任务未归位而延迟评估时，每 N 分钟注入一次 check-in 提示
    //   （GoalCheckinScheduler 消费；指数退避 ×2、最多 3 次 idle check-in）。
    //   null = 未配置 → 默认 30；0 = 显式关闭；<0 按未配置处理。
    //   命名：MyBatis-Flex camelCase→snake 精确映射（goalCheckinMinutes -> goal_checkin_minutes；
    //   同 channelsEnabled -> channels_enabled 先例）。
    private Integer goalCheckinMinutes;

    public Integer getId() { return id; }
    public void setId(Integer id) { this.id = id; }
    public String getTheme() { return theme; }
    public void setTheme(String theme) { this.theme = theme; }
    public String getFontSize() { return fontSize; }
    public void setFontSize(String fontSize) { this.fontSize = fontSize; }
    public String getAccent() { return accent; }
    public void setAccent(String accent) { this.accent = accent; }
    public Boolean getAnimationsEnabled() { return animationsEnabled; }
    public void setAnimationsEnabled(Boolean animationsEnabled) { this.animationsEnabled = animationsEnabled; }
    public String getMainModelName() { return mainModelName; }
    public void setMainModelName(String mainModelName) { this.mainModelName = mainModelName; }
    public String getFastModelName() { return fastModelName; }
    public void setFastModelName(String fastModelName) { this.fastModelName = fastModelName; }
    public String getWeakModelName() { return weakModelName; }
    public void setWeakModelName(String weakModelName) { this.weakModelName = weakModelName; }
    public String getMediumModelName() { return mediumModelName; }
    public void setMediumModelName(String mediumModelName) { this.mediumModelName = mediumModelName; }
    public String getStrongModelName() { return strongModelName; }
    public void setStrongModelName(String strongModelName) { this.strongModelName = strongModelName; }
    public String getSubagentModelName() { return subagentModelName; }
    public void setSubagentModelName(String subagentModelName) { this.subagentModelName = subagentModelName; }
    public Integer getAutoCompactWindow() { return autoCompactWindow; }
    public void setAutoCompactWindow(Integer autoCompactWindow) { this.autoCompactWindow = autoCompactWindow; }
    public String getFallbackModelName() { return fallbackModelName; }
    public void setFallbackModelName(String fallbackModelName) { this.fallbackModelName = fallbackModelName; }
    public String getMultimodalModelName() { return multimodalModelName; }
    public void setMultimodalModelName(String multimodalModelName) { this.multimodalModelName = multimodalModelName; }
    public String getTtsModelName() { return ttsModelName; }
    public void setTtsModelName(String ttsModelName) { this.ttsModelName = ttsModelName; }
    public String getAsrModelName() { return asrModelName; }
    public void setAsrModelName(String asrModelName) { this.asrModelName = asrModelName; }
    // [V340 模型档位 · 向量/重排] embedding_model_name / rerank_model_name ↔ camelCase（MyBatis-Flex 映射）
    public String getEmbeddingModelName() { return embeddingModelName; }
    public void setEmbeddingModelName(String embeddingModelName) { this.embeddingModelName = embeddingModelName; }
    public String getRerankModelName() { return rerankModelName; }
    public void setRerankModelName(String rerankModelName) { this.rerankModelName = rerankModelName; }
    public String getAutoMemoryDirectory() { return autoMemoryDirectory; }
    public void setAutoMemoryDirectory(String autoMemoryDirectory) { this.autoMemoryDirectory = autoMemoryDirectory; }
    public Boolean getAutoMemoryEnabled() { return autoMemoryEnabled; }
    public void setAutoMemoryEnabled(Boolean autoMemoryEnabled) { this.autoMemoryEnabled = autoMemoryEnabled; }
    // [V56] auto_dream_enabled ↔ autoDreamEnabled（MyBatis-Flex snake↔camel 映射；null = 回落默认 true）
    public Boolean getAutoDreamEnabled() { return autoDreamEnabled; }
    public void setAutoDreamEnabled(Boolean autoDreamEnabled) { this.autoDreamEnabled = autoDreamEnabled; }
    // [websearch-ccalign V37] WebSearch 4 列 getter/setter（MyBatis-Flex snake↔camel 映射）
    public String getWebsearchEngine() { return websearchEngine; }
    public void setWebsearchEngine(String websearchEngine) { this.websearchEngine = websearchEngine; }
    public String getApiKey() { return apiKey; }
    public void setApiKey(String apiKey) { this.apiKey = apiKey; }
    public String getProxy() { return proxy; }
    public void setProxy(String proxy) { this.proxy = proxy; }
    public Boolean getWebsearchUseSmallModel() { return websearchUseSmallModel; }
    public void setWebsearchUseSmallModel(Boolean websearchUseSmallModel) { this.websearchUseSmallModel = websearchUseSmallModel; }
    // [websearch-resid R-B] websearch_base_url ↔ websearchBaseUrl（V38 列，MyBatis-Flex snake↔camel 映射）
    public String getWebsearchBaseUrl() { return websearchBaseUrl; }
    public void setWebsearchBaseUrl(String websearchBaseUrl) { this.websearchBaseUrl = websearchBaseUrl; }
    // [websearch-domaincheck V39] websearch_domain_check_url ↔ websearchDomainCheckUrl（MyBatis-Flex snake↔camel 映射）
    public String getWebsearchDomainCheckUrl() { return websearchDomainCheckUrl; }
    public void setWebsearchDomainCheckUrl(String websearchDomainCheckUrl) { this.websearchDomainCheckUrl = websearchDomainCheckUrl; }
    // [V102] webfetch_engine ↔ webfetchEngine（WebFetch 抓取引擎：null/空/builtin / deepseek）
    public String getWebfetchEngine() { return webfetchEngine; }
    public void setWebfetchEngine(String webfetchEngine) { this.webfetchEngine = webfetchEngine; }

    public Boolean getMarketAdminEnabled() { return marketAdminEnabled; }
    public void setMarketAdminEnabled(Boolean marketAdminEnabled) { this.marketAdminEnabled = marketAdminEnabled; }
    // [agent-swarms-setting V42] agent_swarms_enabled ↔ agentSwarmsEnabled（MyBatis-Flex snake↔camel 映射）
    public Boolean getAgentSwarmsEnabled() { return agentSwarmsEnabled; }
    public void setAgentSwarmsEnabled(Boolean agentSwarmsEnabled) { this.agentSwarmsEnabled = agentSwarmsEnabled; }
    // [V44] permission_mode ↔ permissionMode（MyBatis-Flex snake↔camel 映射）
    public String getPermissionMode() { return permissionMode; }
    public void setPermissionMode(String permissionMode) { this.permissionMode = permissionMode; }
    // [V45] classifier_model ↔ classifierModel（MyBatis-Flex snake↔camel 映射）
    public String getClassifierModel() { return classifierModel; }
    public void setClassifierModel(String classifierModel) { this.classifierModel = classifierModel; }
    // [V52] 压缩配置 12 列 getter/setter（MyBatis-Flex snake↔camel 映射）
    public Boolean getAutoCompactEnabled() { return autoCompactEnabled; }
    public void setAutoCompactEnabled(Boolean autoCompactEnabled) { this.autoCompactEnabled = autoCompactEnabled; }
    public Boolean getReactiveCompactEnabled() { return reactiveCompactEnabled; }
    public void setReactiveCompactEnabled(Boolean reactiveCompactEnabled) { this.reactiveCompactEnabled = reactiveCompactEnabled; }
    public Boolean getContextCollapseEnabled() { return contextCollapseEnabled; }
    public void setContextCollapseEnabled(Boolean contextCollapseEnabled) { this.contextCollapseEnabled = contextCollapseEnabled; }
    public Boolean getHistorySnipEnabled() { return historySnipEnabled; }
    public void setHistorySnipEnabled(Boolean historySnipEnabled) { this.historySnipEnabled = historySnipEnabled; }
    public Boolean getSmSessionMemoryEnabled() { return smSessionMemoryEnabled; }
    public void setSmSessionMemoryEnabled(Boolean smSessionMemoryEnabled) { this.smSessionMemoryEnabled = smSessionMemoryEnabled; }
    public Boolean getSmCompactEnabled() { return smCompactEnabled; }
    public void setSmCompactEnabled(Boolean smCompactEnabled) { this.smCompactEnabled = smCompactEnabled; }
    public Boolean getCachedMicrocompactEnabled() { return cachedMicrocompactEnabled; }
    public void setCachedMicrocompactEnabled(Boolean cachedMicrocompactEnabled) { this.cachedMicrocompactEnabled = cachedMicrocompactEnabled; }
    public Boolean getTimeBasedMcEnabled() { return timeBasedMcEnabled; }
    public void setTimeBasedMcEnabled(Boolean timeBasedMcEnabled) { this.timeBasedMcEnabled = timeBasedMcEnabled; }
    public Integer getTimeBasedMcGapMinutes() { return timeBasedMcGapMinutes; }
    public void setTimeBasedMcGapMinutes(Integer timeBasedMcGapMinutes) { this.timeBasedMcGapMinutes = timeBasedMcGapMinutes; }
    public Integer getTimeBasedMcKeepRecent() { return timeBasedMcKeepRecent; }
    public void setTimeBasedMcKeepRecent(Integer timeBasedMcKeepRecent) { this.timeBasedMcKeepRecent = timeBasedMcKeepRecent; }
    public Boolean getDisableCompact() { return disableCompact; }
    public void setDisableCompact(Boolean disableCompact) { this.disableCompact = disableCompact; }
    public Boolean getDisableAutoCompact() { return disableAutoCompact; }
    public void setDisableAutoCompact(Boolean disableAutoCompact) { this.disableAutoCompact = disableAutoCompact; }
    // [V54] 压缩数值 11 列 getter/setter（MyBatis-Flex snake↔camel 映射）
    public Integer getCachedMicrocompactTriggerThreshold() { return cachedMicrocompactTriggerThreshold; }
    public void setCachedMicrocompactTriggerThreshold(Integer cachedMicrocompactTriggerThreshold) { this.cachedMicrocompactTriggerThreshold = cachedMicrocompactTriggerThreshold; }
    public Integer getCachedMicrocompactKeepRecent() { return cachedMicrocompactKeepRecent; }
    public void setCachedMicrocompactKeepRecent(Integer cachedMicrocompactKeepRecent) { this.cachedMicrocompactKeepRecent = cachedMicrocompactKeepRecent; }
    public Integer getSmMinTokens() { return smMinTokens; }
    public void setSmMinTokens(Integer smMinTokens) { this.smMinTokens = smMinTokens; }
    public Integer getSmMinTextBlockMessages() { return smMinTextBlockMessages; }
    public void setSmMinTextBlockMessages(Integer smMinTextBlockMessages) { this.smMinTextBlockMessages = smMinTextBlockMessages; }
    public Integer getSmMaxTokens() { return smMaxTokens; }
    public void setSmMaxTokens(Integer smMaxTokens) { this.smMaxTokens = smMaxTokens; }
    public Integer getSmMinimumMessageTokensToInit() { return smMinimumMessageTokensToInit; }
    public void setSmMinimumMessageTokensToInit(Integer smMinimumMessageTokensToInit) { this.smMinimumMessageTokensToInit = smMinimumMessageTokensToInit; }
    public Integer getSmMinimumTokensBetweenUpdate() { return smMinimumTokensBetweenUpdate; }
    public void setSmMinimumTokensBetweenUpdate(Integer smMinimumTokensBetweenUpdate) { this.smMinimumTokensBetweenUpdate = smMinimumTokensBetweenUpdate; }
    public Integer getSmToolCallsBetweenUpdates() { return smToolCallsBetweenUpdates; }
    public void setSmToolCallsBetweenUpdates(Integer smToolCallsBetweenUpdates) { this.smToolCallsBetweenUpdates = smToolCallsBetweenUpdates; }
    public Integer getMaxConsecutiveAutocompactFailures() { return maxConsecutiveAutocompactFailures; }
    public void setMaxConsecutiveAutocompactFailures(Integer maxConsecutiveAutocompactFailures) { this.maxConsecutiveAutocompactFailures = maxConsecutiveAutocompactFailures; }
    public Integer getMaxPtlRetries() { return maxPtlRetries; }
    public void setMaxPtlRetries(Integer maxPtlRetries) { this.maxPtlRetries = maxPtlRetries; }
    public Integer getMaxCompactStreamingRetries() { return maxCompactStreamingRetries; }
    public void setMaxCompactStreamingRetries(Integer maxCompactStreamingRetries) { this.maxCompactStreamingRetries = maxCompactStreamingRetries; }
    // [V55] snip_nudge_threshold ↔ snipNudgeThreshold（MyBatis-Flex snake↔camel 映射）
    public Integer getSnipNudgeThreshold() { return snipNudgeThreshold; }
    public void setSnipNudgeThreshold(Integer snipNudgeThreshold) { this.snipNudgeThreshold = snipNudgeThreshold; }
    // [prompt-align G0-02 V56] 提示词对齐门控 11 列 getter/setter（MyBatis-Flex snake↔camel 映射）
    public Boolean getTaskReminderEnabled() { return taskReminderEnabled; }
    public void setTaskReminderEnabled(Boolean taskReminderEnabled) { this.taskReminderEnabled = taskReminderEnabled; }
    public Boolean getSystemPromptBoundaryEnabled() { return systemPromptBoundaryEnabled; }
    public void setSystemPromptBoundaryEnabled(Boolean systemPromptBoundaryEnabled) { this.systemPromptBoundaryEnabled = systemPromptBoundaryEnabled; }
    public Boolean getProactiveEnabled() { return proactiveEnabled; }
    public void setProactiveEnabled(Boolean proactiveEnabled) { this.proactiveEnabled = proactiveEnabled; }
    public Boolean getCoordinatorModeEnabled() { return coordinatorModeEnabled; }
    public void setCoordinatorModeEnabled(Boolean coordinatorModeEnabled) { this.coordinatorModeEnabled = coordinatorModeEnabled; }
    public Boolean getSkillSearchIntentEnabled() { return skillSearchIntentEnabled; }
    public void setSkillSearchIntentEnabled(Boolean skillSearchIntentEnabled) { this.skillSearchIntentEnabled = skillSearchIntentEnabled; }
    public Boolean getScratchpadEnabled() { return scratchpadEnabled; }
    public void setScratchpadEnabled(Boolean scratchpadEnabled) { this.scratchpadEnabled = scratchpadEnabled; }
    public Boolean getFrcEnabled() { return frcEnabled; }
    public void setFrcEnabled(Boolean frcEnabled) { this.frcEnabled = frcEnabled; }
    public Boolean getAgentMainThreadEnabled() { return agentMainThreadEnabled; }
    public void setAgentMainThreadEnabled(Boolean agentMainThreadEnabled) { this.agentMainThreadEnabled = agentMainThreadEnabled; }
    public Boolean getVerifyPlanReminderEnabled() { return verifyPlanReminderEnabled; }
    public void setVerifyPlanReminderEnabled(Boolean verifyPlanReminderEnabled) { this.verifyPlanReminderEnabled = verifyPlanReminderEnabled; }
    public String getLanguage() { return language; }
    public void setLanguage(String language) { this.language = language; }
    public String getOutputStyle() { return outputStyle; }
    public void setOutputStyle(String outputStyle) { this.outputStyle = outputStyle; }
    // [V61] enabled_plugins ↔ enabledPlugins（MyBatis-Flex snake↔camel 映射）
    public String getEnabledPlugins() { return enabledPlugins; }
    public void setEnabledPlugins(String enabledPlugins) { this.enabledPlugins = enabledPlugins; }
    // [V61] plugin_claude_fallback ↔ pluginClaudeFallback（MyBatis-Flex snake↔camel 映射）
    public Boolean getPluginClaudeFallback() { return pluginClaudeFallback; }
    public void setPluginClaudeFallback(Boolean pluginClaudeFallback) { this.pluginClaudeFallback = pluginClaudeFallback; }
    // [V72 provider-custom-headers] allow_dynamic_header_values ↔ allowDynamicHeaderValues
    // （MyBatis-Flex snake↔camel 映射；null = 未配置 → 调用方按默认开处理）
    public Boolean getAllowDynamicHeaderValues() { return allowDynamicHeaderValues; }
    public void setAllowDynamicHeaderValues(Boolean allowDynamicHeaderValues) { this.allowDynamicHeaderValues = allowDynamicHeaderValues; }
    // [V100 stream-idle-watchdog] stream_idle_timeout_ms ↔ streamIdleTimeoutMs
    // （MyBatis-Flex snake↔camel 映射；null/<=0 = 未配置 → 回落 env/默认 300000）
    public Integer getStreamIdleTimeoutMs() { return streamIdleTimeoutMs; }
    public void setStreamIdleTimeoutMs(Integer streamIdleTimeoutMs) { this.streamIdleTimeoutMs = streamIdleTimeoutMs; }
    // [V254 外部渠道] channels_enabled ↔ channelsEnabled
    // （MyBatis-Flex snake↔camel 映射；null = 未配置 → 回落 yml nexusai.mcp.channels-enabled）
    public Boolean getChannelsEnabled() { return channelsEnabled; }
    public void setChannelsEnabled(Boolean channelsEnabled) { this.channelsEnabled = channelsEnabled; }
    public Integer getGoalCheckinMinutes() { return goalCheckinMinutes; }
    public void setGoalCheckinMinutes(Integer goalCheckinMinutes) { this.goalCheckinMinutes = goalCheckinMinutes; }

    public Integer getModelMaxConcurrency() { return modelMaxConcurrency; }
    public void setModelMaxConcurrency(Integer modelMaxConcurrency) { this.modelMaxConcurrency = modelMaxConcurrency; }
    // [V302] show_clear_context_on_plan_accept ↔ showClearContextOnPlanAccept（null = 未配置 → 关闭）
    public Boolean getShowClearContextOnPlanAccept() { return showClearContextOnPlanAccept; }
    public void setShowClearContextOnPlanAccept(Boolean showClearContextOnPlanAccept) {
        this.showClearContextOnPlanAccept = showClearContextOnPlanAccept;
    }
    // [V321 peer-settings] cross_session_inbound ↔ crossSessionInbound（null = 未配置 → 运行时 auto）
    public String getCrossSessionInbound() { return crossSessionInbound; }
    public void setCrossSessionInbound(String crossSessionInbound) { this.crossSessionInbound = crossSessionInbound; }
    // [V293] ingest_concurrency_config ↔ ingestConcurrencyConfig（JSON 文本；null/空 = 回落 yml）
    public String getIngestConcurrencyConfig() { return ingestConcurrencyConfig; }
    public void setIngestConcurrencyConfig(String ingestConcurrencyConfig) { this.ingestConcurrencyConfig = ingestConcurrencyConfig; }
    // [V295] mcp_prefetch_on_startup ↔ mcpPrefetchOnStartup（null = 未配置 → 回落 yml）
    public Boolean getMcpPrefetchOnStartup() { return mcpPrefetchOnStartup; }
    public void setMcpPrefetchOnStartup(Boolean mcpPrefetchOnStartup) { this.mcpPrefetchOnStartup = mcpPrefetchOnStartup; }
    // [V298] http_proxy ↔ httpProxy（LLM 专用出站代理；null/空 = 未配置。⛔ 与 web 的 proxy 列无关）
    public String getHttpProxy() { return httpProxy; }
    public void setHttpProxy(String httpProxy) { this.httpProxy = httpProxy; }
    public String getSubagentDefaultRuntime() { return subagentDefaultRuntime; }
    public void setSubagentDefaultRuntime(String v) { this.subagentDefaultRuntime = v; }
    public Boolean getSubagentExternalEnabled() { return subagentExternalEnabled; }
    public void setSubagentExternalEnabled(Boolean v) { this.subagentExternalEnabled = v; }
    // [V333] ask_user_afk_timeout ↔ askUserAfkTimeout（never/60s/5m/10m；null/空/非法 = never）
    public String getAskUserAfkTimeout() { return askUserAfkTimeout; }
    public void setAskUserAfkTimeout(String v) { this.askUserAfkTimeout = v; }
    // [V334] channels_permission_relay_enabled ↔ channelsPermissionRelayEnabled（null = 未配置 → 默认开）
    public Boolean getChannelsPermissionRelayEnabled() { return channelsPermissionRelayEnabled; }
    public void setChannelsPermissionRelayEnabled(Boolean v) { this.channelsPermissionRelayEnabled = v; }
}
