package com.nexusai.model.settings.dto;

import java.util.Map;

/** 响应 / 请求：用户全局设置（singleton）。
 *  <p>[C-05] autoMemoryEnabled 由 settings.json 文件承载键升级为 DB 列承载（V34 建列
 *  auto_memory_enabled，OPD-CM5-C-05 拍板「autoMemoryEnabled 也存 DB + 前端」）：读侧
 *  BundledSkillEnabledGates.readAutoMemoryEnabledSetting 先查 DB 列（前端配置值优先），无则
 *  回落 settings.json 三源真值；写侧 SettingsService 落 DB 列 + writeAutoMemoryToggles 落
 *  {configHome}/settings.json（对齐 CC updateSettingsForSource('userSettings') 双写）。
 *  <p>[V56 · 用户 2026-08-30 拍板] autoDreamEnabled 统一走 DB 表列（V56 建列
 *  auto_dream_enabled）+ 默认开 + 弃用 settings.json 文件承载：读侧 SettingsService.toDto /
 *  BundledSkillEnabledGates.readAutoDreamEnabledSetting 仅读 DB 列；写侧 SettingsService /
 *  writeAutoMemoryToggles 仅落 DB 列（不再读写 settings.json 的 autoDreamEnabled 键）。
 *  <p>[C-05] autoMemoryDirectory 为 DB 列承载（V34 建列 auto_memory_directory）：前端
 *  "模型配置页-环境配置"可配置，对齐 CC 给默认值（未配置 null → AutoMemPaths per-project 默认）。 */
public record SettingsDto(
    Theme theme,
    FontSize fontSize,
    String accent,
    Boolean animationsEnabled,
    String mainModelName,
    String fastModelName,
    // [W2-2] 档位模型四字段（可空）· CC 语义：weak=defaultHaiku（model.ts:131-138）、
    //   medium=defaultSonnet（model.ts:119-128）、strong=defaultOpus（model.ts:105-116）、
    //   subagent=CLAUDE_CODE_SUBAGENT_MODEL DB 承载（agent.ts:43-45，W4 清理 env 路后为唯一来源）
    //   [FN2] 字段改名 xxxModelName：settings 存全名/裸名（前端 ModelPickerModal 传 providerName/modelName）。
    String weakModelName,
    String mediumModelName,
    String strongModelName,
    String subagentModelName,
    // ⚠️ 2026-11-12 删除 maxOutputTokens：V285 已 DROP 该列。
    //   输出上限唯一入口 = models.max_tokens（模型配置页「生成参数 · max tokens」）。
    // [F4] 回落模型（V27 原列 fallback_model_id，V28 RENAME → fallback_model_name，可空）
    String fallbackModelName,
    // [TN1] 多模态/TTS/ASR 档位模型（V28 建列 multimodal_model_name/tts_model_name/asr_model_name，
    //   可空；用户拍板 B：tts/asr 分开承载）· [FN2] 存全名/裸名（前端 ModelPickerModal 传
    //   providerName/modelName）。使用先不使用：仅 settings 层接线（可配置可读取），
    //   LLM 多模态/TTS/ASR 调用未接线不上发。
    String multimodalModelName,
    String ttsModelName,
    String asrModelName,
    // [W3-1] 压缩窗口上限（V26 列 auto_compact_window，可空；CC 语义 = autoCompact.ts:40-46
    //   CLAUDE_CODE_AUTO_COMPACT_WINDOW 迁移为 settings：>0 时 Math.min(模型窗口, 值) 只缩不扩、
    //   null = 不限制。CompactThresholdSystem 直读 DB 列，本字段经 settings API 暴露/写入）
    Integer autoCompactWindow,
    // [C-05] auto 记忆目录路径（V34 列 auto_memory_directory，DB 承载；前端"模型配置页-环境配置"
    //   可配置，对齐 CC 给默认值；null = 未配置 → AutoMemPaths per-project 默认计算）
    String autoMemoryDirectory,
    // [C-05] auto 记忆总开关（V34 列 auto_memory_enabled，DB 承载 + settings.json 双写；null = 不覆盖）
    Boolean autoMemoryEnabled,
    // [V56 · 用户 2026-08-30 拍板] auto-dream 总开关（V56 列 auto_dream_enabled，DB 承载；
    //   默认开——null = 门控回落默认 true（AutoDreamConsolidator.isAutoDreamEnabledBySettingsOrEnv）；
    //   弃用 settings.json 文件承载键，不再读写文件）
    Boolean autoDreamEnabled,
    // [websearch-ccalign V37] WebSearch 配置（DB 承载，前端可配置；null = 不覆盖/兜底默认）。
    //   websearchEngine：引擎选择（anysearch/duckduckgo，缺省 "anysearch" Java 端兜底）。
    //   apiKey：WebSearch 引擎通用 API key（anysearch Bearer；空 → WebSearchTool 内置默认兜底）。
    //   proxy：WebSearch 引擎通用 HTTP 代理（String host:port；空 → 直连）。
    //   websearchUseSmallModel：对齐 CC tengu_plum_vx3（WebSearchTool.ts:262-265）——true → fast 档
    //     注释模型；false/缺省 → 主循环模型。
    //     [R1 返工] 组件名 websearchUseSmallModel（小写 s），匹配 SettingsRecord 字段
    //     websearchUseSmallModel → V37 列 websearch_use_small_model（MyBatis-Flex snake 映射）。
    String websearchEngine,
    String apiKey,
    String proxy,
    Boolean websearchUseSmallModel,
    // [websearch-resid R-B] anysearch API base URL（V38 列 websearch_base_url，DB 承载；null = 兜底默认
    //   AnySearchEngine.DEFAULT_BASE_URL）。WebSearchTool readBaseUrl 消费（空 → 默认）。
    String websearchBaseUrl,
    // [websearch-domaincheck V39] 域预检端点（V39 列 websearch_domain_check_url，DB 承载；null = 跳过预检，
    //   skipDomainCheck=true，不依赖 api.anthropic.com）。WebFetchTool.resolveSecurity 消费——配了 → 预检
    //   该端点（can_fetch JSON 语义不变）；空 → 跳过（用户 2026-08-23 拍板「api.anthropic.com 不要预检」）。
    String websearchDomainCheckUrl,
    // [agent-swarms-setting V42] Agent Swarms 开关（V42 列 agent_swarms_enabled，DB 承载；
    //   null = 未配置 → TaskSystemConfig 静态覆盖标志不生效，维持 CC 原判定链）
    Boolean agentSwarmsEnabled,
    // [V44] 全局默认权限模式（V44 列 settings.permission_mode，DB 承载，可空）· CC original:
    //   settings.permissions.defaultMode（permissionSetup.ts:743-771）；null = 未配置 →
    //   回落 settings.json defaultMode（InitialPermissionModeSource 磁盘三源 user<project<local）→
    //   default。前端 AppSettings types.ts:347 已建模，GET /api/v1/settings 期望返回该字段。
    String permissionMode,
    // [V45] Yolo 权限分类器模型（V45 列 settings.classifier_model，DB 承载，可空）· CC original:
    //   tengu_auto_mode_config.model（yoloClassifier.ts:1354-1356）/ getClassifierModel()（:1345-1361）。
    //   null = 未配置 → YoloClassifierImpl 兜底主循环模型（yml 覆写 nexusai.classifier.model 仍优先）。
    String classifierModel,
    // [V52 token-compact-fix B1-1] 压缩配置 12 列（V52 建列，DB 承载，前端「环境配置」可配；
    //   全部可空 = 回落 CC 原判定链）。各列 CC original（详见 SettingsRecord.java V52 JavaDoc）：
    //   autoCompactEnabled → CC config.ts:594；reactiveCompactEnabled → CC reactiveCompact.ts:43-44；
    //   contextCollapseEnabled → CC contextCollapse/index.ts:45；historySnipEnabled → CC query.ts:115/401-405；
    //   smSessionMemoryEnabled → CC sessionMemoryCompact.ts:410-413；smCompactEnabled → CC sessionMemoryCompact.ts:414-416；
    //   cachedMicrocompactEnabled → CC microCompact.ts:296-302（[R5] null = 回落 false）；
    //   timeBasedMcEnabled → CC timeBasedMCConfig.ts:19-27；timeBasedMcGapMinutes → CC timeBasedMCConfig.ts:22-25（默认 60）；
    //   timeBasedMcKeepRecent → CC timeBasedMCConfig.ts:26-27（默认 5）；
    //   disableCompact → CC DISABLE_COMPACT（autoCompact.ts:148/253）；disableAutoCompact → CC DISABLE_AUTO_COMPACT（autoCompact.ts:152）。
    //   null = 不覆盖（回落 env/FeatureFlags/硬编码默认）。
    Boolean autoCompactEnabled,
    Boolean reactiveCompactEnabled,
    Boolean contextCollapseEnabled,
    Boolean historySnipEnabled,
    Boolean smSessionMemoryEnabled,
    Boolean smCompactEnabled,
    Boolean cachedMicrocompactEnabled,
    Boolean timeBasedMcEnabled,
    Integer timeBasedMcGapMinutes,
    Integer timeBasedMcKeepRecent,
    Boolean disableCompact,
    Boolean disableAutoCompact,
    // [V54 token-compact-fix B1-1 续] 压缩数值 11 列（V54 建列，DB 承载，前端「环境配置」可配；
    //   全部可空 = 回落 CC 硬编码默认）。各列 CC original（详见 SettingsRecord.java V54 JavaDoc）：
    //   cachedMicrocompactTriggerThreshold → CC cachedMicrocompact.ts:19（默认 10）；
    //   cachedMicrocompactKeepRecent → CC cachedMicrocompact.ts:20（默认 5）；
    //   smMinTokens → CC sessionMemoryCompact.ts:57-61（默认 10000）；
    //   smMinTextBlockMessages → CC sessionMemoryCompact.ts:59（默认 5）；
    //   smMaxTokens → CC sessionMemoryCompact.ts:60（默认 40000）；
    //   smMinimumMessageTokensToInit → CC sessionMemoryUtils.ts:33（默认 10000）；
    //   smMinimumTokensBetweenUpdate → CC sessionMemoryUtils.ts:34（默认 5000）；
    //   smToolCallsBetweenUpdates → CC sessionMemoryUtils.ts:35（默认 3）；
    //   maxConsecutiveAutocompactFailures → CC autoCompact.ts:70（默认 3）；
    //   maxPtlRetries → CC compact.ts:227（默认 3）；
    //   maxCompactStreamingRetries → CC compact.ts:131（默认 2）。
    //   null = 不覆盖（回落硬编码默认）。
    Integer cachedMicrocompactTriggerThreshold,
    Integer cachedMicrocompactKeepRecent,
    Integer smMinTokens,
    Integer smMinTextBlockMessages,
    Integer smMaxTokens,
    Integer smMinimumMessageTokensToInit,
    Integer smMinimumTokensBetweenUpdate,
    Integer smToolCallsBetweenUpdates,
    Integer maxConsecutiveAutocompactFailures,
    Integer maxPtlRetries,
    Integer maxCompactStreamingRetries,
    // [V55 fix-transcript-nudge · snip-nudge-percent 2026-09-13] snip nudge 阈值
    //   （V55 列 snip_nudge_threshold，DB 承载；前端「环境配置」可配）。
    //   语义 = 「上下文剩余百分比」，值域 1..100（旧「消息数」语义及其窗口自适应档位已删除）。
    //   null = 未配置 → 回落默认 30%；越界值显式暴露而非静默取用：
    //     读侧 SnipCompactor.resolveSnipNudgeRemainingPercent 回落 30% + WARN，
    //     写侧 SettingsService.update 抛 ValidationException（400，不落库）。
    //   关闭 nudge 请用 history_snip_enabled，不要用 0（0 按非法处理，防旧语义静默翻转行为）。
    //   消费点：CompactSettingsResolver.snipNudgeThreshold() 实时读 + AgentLoopContext nudge 门。
    Integer snipNudgeThreshold,
    // [prompt-align G0-02 V56] 提示词对齐门控 11 列（V56 建列，DB 承载，前端「环境配置」可配；
    //   全部可空 = 回落 CC 原判定链）。各列 CC original（详见 SettingsRecord.java V56 JavaDoc）：
    //   taskReminderEnabled → CC isTodoV2Enabled（utils/tasks.ts:133-139）+ task_reminder
    //     附件（utils/messages.ts:3680-3698）；
    //   systemPromptBoundaryEnabled → CC constants/prompts.ts:572-573（BOUNDARY MARKER
    //     @572 + shouldUseGlobalCacheScope 门 @573）+ utils/betas.ts:227-233；
    //   proactiveEnabled → CC utils/systemPrompt.ts:105；coordinatorModeEnabled → CC
    //     systemPrompt.ts:63-65；skillSearchIntentEnabled → CC intentNormalize.ts:80；
    //   scratchpadEnabled → CC constants/prompts.ts:797-819；frcEnabled → CC prompts.ts:821-839；
    //   agentMainThreadEnabled → CC systemPrompt.ts:77-83；verifyPlanReminderEnabled → CC
    //     messages.ts:4240-4251；language → CC prompts.ts:142-149；outputStyle → CC prompts.ts:151-158。
    //   null = 不覆盖（回落 env/FeatureFlags/硬编码默认/既有判定类）。消费点经
    //   PromptAlignSettingsResolver 实时读，写库即生效。
    Boolean taskReminderEnabled,
    Boolean systemPromptBoundaryEnabled,
    Boolean proactiveEnabled,
    Boolean coordinatorModeEnabled,
    Boolean skillSearchIntentEnabled,
    Boolean scratchpadEnabled,
    Boolean frcEnabled,
    Boolean agentMainThreadEnabled,
    Boolean verifyPlanReminderEnabled,
    String language,
    String outputStyle,
    // [V61 插件配置 DB 化 · 2026-09-01 用户拍板] 插件双读配置（V61 建列，DB 承载，前端可配；
    //   可空 = 回落原判定链）：
    //   enabledPlugins：插件启停映射（Map<String,Boolean>，settings.enabled_plugins JSON 文本，
    //     前端插件管理页写入；null = 未配置 → InstalledPluginsManager 读链回落 ConfigStorage
    //     settings.json → CC settings（~/.claude/settings.json）双读，nexusai 优先 + 同 name nexusai 赢）。
    //   pluginClaudeFallback：插件双读开关（settings.plugin_claude_fallback 0/1；null = 未配置 →
    //     插件双读回落默认 true，原 yml nexusai.feature.plugin-claude-fallback:true 语义迁移 DB）。
    Map<String, Boolean> enabledPlugins,
    Boolean pluginClaudeFallback,
    // [V72 provider-custom-headers D6 · 2026-09-13 补] 提供商自定义 header 的占位符展开开关
    //   （settings.allow_dynamic_header_values 0/1，默认开；null = 未配置 → 默认开）。
    //   true → header 值里的 ${session_id} 按会话展开；false → 统一落 DynamicHeaderExpander
    //   .STATIC_FALLBACK（nexusai-static）。
    //   ⚠️ 三处必须同步，缺一处 = 前端开关「点了等于没点」（GET 恒显默认、PUT 被静默丢弃）：
    //     ① 本字段 ② SettingsService.toDto 透出 ③ SettingsService.update 的 null-skip merge 分支。
    Boolean allowDynamicHeaderValues,
    // [V100 stream-idle-watchdog] 流空闲超时毫秒（settings.stream_idle_timeout_ms 列，前端「设置→通用」页可配；
    //   null/<=0 = 未配置 → env(CLAUDE_STREAM_IDLE_TIMEOUT_MS)/默认 300000；有效下限 300000）。
    //   ⚠️ 三处必须同步（同上）：① 本字段 ② SettingsService.toDto 透出 ③ SettingsService.update 的 merge 分支。
    Integer streamIdleTimeoutMs,
    // [V102] WebFetch 抓取引擎（null/空/'builtin' → 内置本地抓取；'deepseek' → DeepSeek /v1/tools/fetch）。
    //   放在末尾以保持既有构造点参数顺序不变（仅需尾参补 null）。
    String webfetchEngine,
    // [V103] 市场管理员模式（settings.market_admin_enabled 0/1，默认关）。
    //   用户裁定 2026-10-21：普通用户不该看到「市场管理」（版本历史/回滚/全量清单），
    //   但**上架**所有人可用（市场弹窗「＋ 添加」）。登录权限上线前先用本开关收口。
    //   ⚠️ 三处必须同步（同 webfetchEngine）：① 本字段 ② SettingsService.toDto ③ update 的 merge 分支。
    Boolean marketAdminEnabled,
    // [V254 外部渠道] 外部渠道（channel）总开关（settings.channels_enabled 0/1，默认关）。
    //   true → 允许 MCP channel server 注册入站通知 handler（ChannelNotificationGate 门序[2]）；
    //   false → 通道消息不进来。前端「设置→高级」独立开关，改完即生效（DB 实时读）。
    //   null = 未配置 → 回落 yml nexusai.mcp.channels-enabled（默认 false）。
    //   ⚠️ 三处必须同步（同 marketAdminEnabled）：① 本字段 ② SettingsService.toDto ③ update 的 merge 分支。
    //   放在末尾以保持既有构造点参数顺序不变（仅需尾参补 null）。
    Boolean channelsEnabled,
    // [V258 goal-checkin] 目标 check-in 间隔（settings.goal_checkin_minutes，单位分钟）。
    //   对齐 CC claude.exe v2.1.318 `CLAUDE_CODE_GOAL_CHECKIN_MINUTES`（默认 30）。
    //   目标因后台任务未归位而延迟评估时，每 N 分钟注入一次 check-in 提示
    //   （GoalCheckinScheduler 消费；指数退避 ×2、最多 3 次）。
    //   null/<=0 = 未配置 → 默认 30；要显式关闭请填 0（但 0 与 null 在 UI 上并列显示）。
    //   ⚠️ 三处必须同步（同 channelsEnabled）：① 本字段 ② SettingsService.toDto ③ update 的 merge 分支。
    //   放在末尾以保持既有构造点参数顺序不变（仅需尾参补 null）。
    Integer goalCheckinMinutes,
    // [V259 external-agent] 子代理外部运行时的两个透出字段。
    //   ⚠️ 三处必须同步（同 channelsEnabled / goalCheckinMinutes）：
    //   ① 本字段 ② SettingsService.toDto ③ update 的 merge 分支。
    //   放在末尾以保持既有构造点参数顺序不变（仅需尾参补 null）。
    //   ⛔ 曾被并发会话的整体覆盖误删，导致 SettingsService / SubagentTool 引用不到。
    //
    //   ⛔⛔ 值域 = **runtime id**（claude / codex / opencode / pi），**不是 agentType**
    //   （codex-external 那种）。两者是不同的命名空间：agentType 是 md 里的 name，
    //   runtime 是 md 里的 sub-runtime。派发侧（SubagentTool.setSettingsService）按
    //   runtime id 去 registry 里反查 agentType ⇒ 这里存 agentType 会永远查不到 ⇒ 回落内置。
    //   ⛔ 写侧（SettingsService.update）只认 runtime id，传 agentType 一律 400（fail loud）。
    String subagentDefaultRuntime,
    Boolean subagentExternalEnabled,
    /**
     * 后台向量化并发上限的全局默认 · settings.model_max_concurrency（V292）。
     *
     * <p>对齐源站系统设置 {@code model.max_concurrency}。模型级
     * {@code models.max_concurrency} 未配（null/0）时用本值；null/≤0 再回落常量 32。
     * 只影响后台入库/图片向量化，不影响交互式问答。
     *
     * <p>⚠️ 三处必须同步（同 channelsEnabled）：① 本字段 ② SettingsService.toDto
     * ③ update 的 merge 分支。放在末尾以保持既有构造点参数顺序不变。
     */
    Integer modelMaxConcurrency,
    /**
     * [V302] 计划审批卡是否显示「批准并清空上下文执行」（settings.show_clear_context_on_plan_accept）。
     * null/0 = 关闭（审批卡只显示保留上下文）；1 = 显示清空上下文选项并二次确认。
     * ⚠️ 三处必须同步：① 本字段 ② SettingsService.toDto ③ update 的 merge 分支。
     */
    Boolean showClearContextOnPlanAccept,
    /**
     * [V321 peer-settings] 跨会话入站策略（settings.cross_session_inbound，可空 TEXT）。
     *
     * <p>GET 返回原始选择：{@code accept}/{@code hold}/{@code refuse} 或 {@code null}（= 未设置，
     * 运行时按「自动（按权限模式）」处理，不默认 accept，也不把运行时推导结果写回）。
     *
     * <p>PUT 三态：省略字段 = 保持旧值；显式 {@code "auto"} = 清列回 NULL；其余三值 = 设值；
     * 其它值 → 400（{@link com.nexusai.infra.exception.ValidationException}），不静默接受。
     *
     * <p>放在末尾以保持既有构造点参数顺序不变（仅需尾参补 null）。
     */
    String crossSessionInbound,
    /**
     * [V333 AFK] AskUserQuestion 的 AFK 超时档位（settings.ask_user_afk_timeout）。
     *
     * <p>值域对齐 CC {@code askUserQuestionTimeout}：{@code never} / {@code 60s} / {@code 5m} /
     * {@code 10m}。GET 返回原值（NULL = 未配置 → 前端显示 never）；PUT 三态同
     * {@code crossSessionInbound}：省略 = 保持旧值、{@code never} = 设 never（不删列）、其它非法值 400。
     *
     * <p>⛔ 这里只透出设置值，真正生效的时长由
     * {@code AskUserQuestionAfkTimeoutResolver} 在「生成本次权限请求」时解析（env 可覆盖时长，
     * 但设置 never 时一律关闭）。
     */
    String askUserAfkTimeout,
    /**
     * [V334] 权限中继总闸（settings.channels_permission_relay_enabled）。
     *
     * <p>默认<b>开</b>（null/未配置 = 开）。⛔ 它只是「允许中继」：真正推送还要
     * {@code channelsEnabled} 也开、且该会话已绑定渠道。
     */
    Boolean channelsPermissionRelayEnabled,
    // [V340 模型档位 · 向量/重排] 知识库检索专用模型档位（全名/裸名，可空）。
    //   读取链：档位(本二字段) → kb_config 显式值 → autoPick；⛔ 一键配置不覆盖。
    String embeddingModelName,
    String rerankModelName
) {

    /**
     * 70 参兼容构造器 · 承接「加了 goalCheckinMinutes 之前」的全部调用点。
     *
     * <p><b>WHY 用转发构造器而不是改所有调用点</b>：与 {@code GenericHook.HookResult}
     * 的 18 参转发构造器、{@code SessionGoal} 的 6 参转发构造器同一范式 —— 唯一真源仍是
     * record 的全部字段，转发构造器只让旧调用点不必立刻补一个 null（本仓测试侧 12 处构造点）。
     * 这是纯追加，不是「破约留兼容壳」。
     */
    public SettingsDto(
        Theme theme,
        FontSize fontSize,
        String accent,
        Boolean animationsEnabled,
        String mainModelName,
        String fastModelName,
        String weakModelName,
        String mediumModelName,
        String strongModelName,
        String subagentModelName,
        String fallbackModelName,
        String multimodalModelName,
        String ttsModelName,
        String asrModelName,
        Integer autoCompactWindow,
        String autoMemoryDirectory,
        Boolean autoMemoryEnabled,
        Boolean autoDreamEnabled,
        String websearchEngine,
        String apiKey,
        String proxy,
        Boolean websearchUseSmallModel,
        String websearchBaseUrl,
        String websearchDomainCheckUrl,
        Boolean agentSwarmsEnabled,
        String permissionMode,
        String classifierModel,
        Boolean autoCompactEnabled,
        Boolean reactiveCompactEnabled,
        Boolean contextCollapseEnabled,
        Boolean historySnipEnabled,
        Boolean smSessionMemoryEnabled,
        Boolean smCompactEnabled,
        Boolean cachedMicrocompactEnabled,
        Boolean timeBasedMcEnabled,
        Integer timeBasedMcGapMinutes,
        Integer timeBasedMcKeepRecent,
        Boolean disableCompact,
        Boolean disableAutoCompact,
        Integer cachedMicrocompactTriggerThreshold,
        Integer cachedMicrocompactKeepRecent,
        Integer smMinTokens,
        Integer smMinTextBlockMessages,
        Integer smMaxTokens,
        Integer smMinimumMessageTokensToInit,
        Integer smMinimumTokensBetweenUpdate,
        Integer smToolCallsBetweenUpdates,
        Integer maxConsecutiveAutocompactFailures,
        Integer maxPtlRetries,
        Integer maxCompactStreamingRetries,
        Integer snipNudgeThreshold,
        Boolean taskReminderEnabled,
        Boolean systemPromptBoundaryEnabled,
        Boolean proactiveEnabled,
        Boolean coordinatorModeEnabled,
        Boolean skillSearchIntentEnabled,
        Boolean scratchpadEnabled,
        Boolean frcEnabled,
        Boolean agentMainThreadEnabled,
        Boolean verifyPlanReminderEnabled,
        String language,
        String outputStyle,
        Map<String, Boolean> enabledPlugins,
        Boolean pluginClaudeFallback,
        Boolean allowDynamicHeaderValues,
        Integer streamIdleTimeoutMs,
        String webfetchEngine,
        Boolean marketAdminEnabled,
        Boolean channelsEnabled
    ) {
        this(theme, fontSize, accent, animationsEnabled, mainModelName, fastModelName,
            weakModelName, mediumModelName, strongModelName, subagentModelName,
            fallbackModelName, multimodalModelName, ttsModelName, asrModelName,
            autoCompactWindow, autoMemoryDirectory, autoMemoryEnabled, autoDreamEnabled,
            websearchEngine, apiKey, proxy, websearchUseSmallModel, websearchBaseUrl,
            websearchDomainCheckUrl, agentSwarmsEnabled, permissionMode, classifierModel,
            autoCompactEnabled, reactiveCompactEnabled, contextCollapseEnabled, historySnipEnabled,
            smSessionMemoryEnabled, smCompactEnabled, cachedMicrocompactEnabled, timeBasedMcEnabled,
            timeBasedMcGapMinutes, timeBasedMcKeepRecent, disableCompact, disableAutoCompact,
            cachedMicrocompactTriggerThreshold, cachedMicrocompactKeepRecent, smMinTokens,
            smMinTextBlockMessages, smMaxTokens, smMinimumMessageTokensToInit,
            smMinimumTokensBetweenUpdate, smToolCallsBetweenUpdates, maxConsecutiveAutocompactFailures,
            maxPtlRetries, maxCompactStreamingRetries, snipNudgeThreshold, taskReminderEnabled,
            systemPromptBoundaryEnabled, proactiveEnabled, coordinatorModeEnabled,
            skillSearchIntentEnabled, scratchpadEnabled, frcEnabled, agentMainThreadEnabled,
            verifyPlanReminderEnabled, language, outputStyle, enabledPlugins, pluginClaudeFallback,
            allowDynamicHeaderValues, streamIdleTimeoutMs, webfetchEngine, marketAdminEnabled,
            channelsEnabled, null, null, null, null, null, null, null, null, null, null);
    }
}
