package com.nexusai.domain.settings;

import com.nexusai.application.agent.permission.PermissionMode;
import com.nexusai.model.settings.dto.FontSize;
import com.nexusai.model.settings.dto.ModelTierRole;
import com.nexusai.model.settings.dto.SettingsDto;
import com.nexusai.model.settings.dto.Theme;
import com.nexusai.repository.settings.entity.SettingsRecord;
import com.nexusai.infra.exception.NotFoundException;
import com.nexusai.infra.exception.ValidationException;
import com.nexusai.repository.settings.mapper.SettingsMapper;
import com.nexusai.application.agent.memory.AutoMemPaths;
import com.nexusai.application.agent.tasks.TaskSystemConfig;
import com.nexusai.application.agent.skill.BundledSkillEnabledGates;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.Map;
import java.util.Objects;

import jakarta.annotation.PostConstruct;

/**
 * Settings 业务逻辑（singleton, id=1）：
 * - get：读 id=1 行（V1__init_schema.sql 已默认插入）
 * - update：merge 策略（部分字段 PUT 保留其它字段），最后写回 id=1
 */
@Service
public class SettingsService {

    private static final Logger log = LoggerFactory.getLogger(SettingsService.class);

    private static final int SINGLETON_ID = 1;

    /** [V61] enabledPlugins 列 JSON 文本序列化/反序列化（Map<String,Boolean> ↔ TEXT）。 */
    private static final ObjectMapper JSON = new ObjectMapper();

    @Autowired private SettingsMapper settingsMapper;

    /** [V340] 档位写校验用（no-op 于 POJO 单测：未装配时跳过校验，仅 debug 日志）。 */
    @Autowired(required = false) private com.nexusai.repository.provider.mapper.ModelMapper tierModelMapper;

    /** [V340] 档位写校验用（同 {@link #tierModelMapper}）。 */
    @Autowired(required = false) private com.nexusai.repository.provider.mapper.ProviderMapper tierProviderMapper;

    // [IMPL-10] DEL-CCE-03: hookRegistry（ConfigChange 发射）字段已删除（发射随删除）。
    /**
     * [IMPL-08 D8-1] 多来源 hooks 配置加载链（applySettingsChange 等价调用点）。
     * REST 更新 settings 后刷新 hooks 快照 · 对齐 CC applySettingsChange.ts:42
     * {@code updateHooksConfigSnapshot()}（settings 变更 → 运行中 hook 生效）。
     * null → 无 bean（跳过）。
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.nexusai.application.agent.permission.hook.MultiSourceHooksConfigLoader hooksConfigLoader;

    /**
     * [C-1 · 实施阶段补充登记 4 · memoize 冻结] AutoMemPaths 生产 @Bean 单例
     * （ToolRegistrationConfig.autoMemPaths，memoryStorage/memoryScanner/MemoryPrefetcher/
     * ReadFileTool 共用同一实例）。update 检测 autoMemoryDirectory 变更时调 clearCache()
     * 清 memoize 缓存（getAutoMemPath 按 projectRoot 槽缓存 → 运行期改 DB 列后单例不再
     * 保持旧路径至 JVM 重启）。null → 无 bean（跳过 · 测试 POJO 场景零行为变化）。
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private AutoMemPaths autoMemPaths;

    /**
     * [C-05 · OPD-CM5-C-05] 装配后把 SettingsMapper 桥接到 AutoMemPaths / BundledSkillEnabledGates
     * 静态持有，使 auto_memory_directory / auto_memory_enabled 的 DB settings 列可被读链消费
     * （前端"模型配置页-环境配置"配置后立即生效）。对齐 AnthropicSdkProvider 桥接惯例：
     * POJO 单测不触发 Spring → 静态为 null → 读链回落 settings 文件（零行为变化）。
     */
    @PostConstruct
    void bridgeAutoMemorySettingsMapper() {
        AutoMemPaths.bridgeSettingsMapper(settingsMapper);
        BundledSkillEnabledGates.bridgeSettingsMapper(settingsMapper);
        if (log.isInfoEnabled()) {
            log.info("[SettingsService] autoMemoryDirectory/autoMemoryEnabled DB 列桥接注入完成（C-05 前端可配）");
        }
    }

    /**
     * [agent-swarms-global] 装配 settings.agentSwarmsEnabled 实时 DB 读源到 TaskSystemConfig
     * （全局开关，换会话不依赖 get/update 触发刷新）。对齐 ModelConfigResolver.installModelNameResolverTierSources
     * （ModelConfigResolver.java:58-66 @PostConstruct 静态 Supplier 注入）：每次
     * {@link TaskSystemConfig#isAgentSwarmsEnabled()} 调用实时 {@link #readDbAgentSwarmsEnabled()}
     * selectOneById(SINGLETON_ID)，全局配置所有会话即时生效。POJO 单测不触发 Spring → source 不安装
     * → isAgentSwarmsEnabled() 回落 setAgentSwarmsSettingsOverride 测试 seam（零行为变化）。
     */
    @PostConstruct
    void bridgeAgentSwarmsSettingsSource() {
        TaskSystemConfig.installAgentSwarmsSettingsSource(this::readDbAgentSwarmsEnabled);
        if (log.isInfoEnabled()) {
            log.info("[SettingsService] agentSwarmsEnabled 实时 DB 读源注入完成（全局配置，换会话无需 get/update 即生效）");
        }
    }

    /**
     * [provider-custom-headers D6] 装配 settings.allow_dynamic_header_values 实时 DB 读源到
     * {@link ProviderHeaderInjector}（全局开关，前端「设置 · 高级」改完下一个请求即生效）。
     *
     * <p><b>位置照抄</b>上一方法 {@link #bridgeAgentSwarmsSettingsSource}（同为「static 代码要读
     * DB settings」的既有范式）：安装点在 @PostConstruct，读源是本类自己的
     * {@link #readDbAllowDynamicHeaderValues()}。
     *
     * <p>POJO 单测不触发 Spring → 读源不安装 → {@code ProviderHeaderInjector.gateEnabled()} 回落
     * 默认 true（V72 列默认值，D6 默认开，零行为变化）。
     */
    @PostConstruct
    void bridgeAllowDynamicHeaderValuesSource() {
        com.nexusai.infra.llm.ProviderHeaderInjector.installGateSource(this::readDbAllowDynamicHeaderValues);
        if (log.isInfoEnabled()) {
            log.info("[SettingsService] allowDynamicHeaderValues 实时 DB 读源注入完成（全局配置，换会话无需 get/update 即生效）");
        }
    }

    /**
     * [V254 外部渠道] 装配 settings.channels_enabled 实时 DB 读源到
     * {@link com.nexusai.application.agent.mcp.ChannelNotificationGate}。
     *
     * <p><b>位置照抄</b>上一方法 {@link #bridgeAllowDynamicHeaderValuesSource}（同为「static 代码要读
     * DB settings」的既有范式）：安装点在 @PostConstruct，读源是本类自己的
     * {@link #readDbChannelsEnabled()}（三态：null = 未配置 → 回落 yml 兜底）。
     *
     * <p>POJO 单测不触发 Spring → 读源不安装 → 门序[2] 回落 yml 值（默认 false，fail-closed）。
     */
    @PostConstruct
    void bridgeChannelsEnabledSource() {
        com.nexusai.application.agent.mcp.ChannelNotificationGate.installChannelsEnabledSource(this::readDbChannelsEnabled);
        if (log.isInfoEnabled()) {
            log.info("[SettingsService] channelsEnabled 实时 DB 读源注入完成（前端「设置→高级」改完下一条通道消息即生效）");
        }
    }

    /**
     * [V298] 装配 settings.http_proxy 实时 DB 读源到
     * {@link com.nexusai.infra.llm.OutboundProxy}（LLM 专用出站代理）。
     *
     * <p><b>位置照抄</b>上一方法 {@link #bridgeChannelsEnabledSource}（同为「static 代码要读
     * DB settings」的既有范式）：安装点在 @PostConstruct，读源是本类自己的
     * {@link #readDbHttpProxy()}。保存后下一次出站请求即读到新值（OutboundProxy 每请求调
     * supplier，不缓存）⇒ 改代理不用重启。
     *
     * <p>⛔ 只桥给 LLM：WebSearch / WebFetch 走各自的 {@code settings.proxy}，
     * 本读源不会也不该被 web 侧消费。
     *
     * <p>POJO 单测不触发 Spring → 读源不安装 → OutboundProxy 回落环境变量（零行为变化）。
     */
    @PostConstruct
    void bridgeHttpProxySource() {
        com.nexusai.infra.llm.OutboundProxy.installDbSource(this::readDbHttpProxy);
        if (log.isInfoEnabled()) {
            log.info("[SettingsService] httpProxy 实时 DB 读源注入完成（LLM 专用出站代理，保存后下一次请求生效）");
        }
    }

    public SettingsDto get() {
        SettingsRecord s = settingsMapper.selectOneById(SINGLETON_ID);
        if (s == null) throw new NotFoundException("Settings row not found (id=" + SINGLETON_ID + ")");
        SettingsDto dto = toDto(s);
        // [agent-swarms-setting V42 + agent-swarms-global] 读库后同步静态覆盖标志（兼容 POJO 单测契约）：
        //   生产权威源为 @PostConstruct 安装的实时 DB 读源（bridgeAgentSwarmsSettingsSource，source 优先，
        //   此处 override 不参与判定）；POJO 无 Spring → source 未安装 → 此处 override 回落生效（测试 seam）。
        //   保留调用零行为变化。
        TaskSystemConfig.setAgentSwarmsSettingsOverride(dto.agentSwarmsEnabled());
        return dto;
    }

    public SettingsDto update(SettingsDto req) {
        SettingsRecord s = settingsMapper.selectOneById(SINGLETON_ID);
        if (s == null) throw new NotFoundException("Settings row not found (id=" + SINGLETON_ID + ")");

        // merge 策略：仅覆盖非空字段
        if (req.theme() != null) s.setTheme(req.theme().name());
        if (req.fontSize() != null) s.setFontSize(req.fontSize().name());
        if (req.accent() != null) s.setAccent(req.accent());
        if (req.animationsEnabled() != null) s.setAnimationsEnabled(req.animationsEnabled());
        // [FN2] 档位/主/回落模型字段 merge（xxxModelName：settings 存全名/裸名，全名反查唯一路径）
        if (req.mainModelName() != null) s.setMainModelName(req.mainModelName());
        if (req.fastModelName() != null) s.setFastModelName(req.fastModelName());
        // [W2-2] 档位四字段 merge（weak/medium/strong/subagent）
        if (req.weakModelName() != null) s.setWeakModelName(req.weakModelName());
        if (req.mediumModelName() != null) s.setMediumModelName(req.mediumModelName());
        if (req.strongModelName() != null) s.setStrongModelName(req.strongModelName());
        if (req.subagentModelName() != null) s.setSubagentModelName(req.subagentModelName());
        // ⚠️ 2026-11-12 max_output_tokens 已废弃：输出上限唯一入口 = 模型配置页
        //   「生成参数 · max tokens」（models.max_tokens）。本设置项不再参与 max_tokens 解析，
        //   也不再接受写入（原 [F1] 有界 override 层已从 AnthropicSdkProvider 撤掉）。
        // [F4] 回落模型 merge（null = 不覆盖）
        if (req.fallbackModelName() != null) s.setFallbackModelName(req.fallbackModelName());
        // [TN1] 多模态/TTS/ASR 档位 merge（null = 不覆盖；使用先不使用：可配置可读取，不上发 LLM）
        if (req.multimodalModelName() != null) s.setMultimodalModelName(req.multimodalModelName());
        if (req.ttsModelName() != null) s.setTtsModelName(req.ttsModelName());
        if (req.asrModelName() != null) s.setAsrModelName(req.asrModelName());
        // [V340 模型档位 · 向量/重排] merge + 类型校验（null = 不覆盖）：
        //   绑定的模型必须存在且 models.type 匹配（embedding/rerank），否则 400 ——
        //   「一键配置」批量写与本端点直写都经此兜底，⛔ 把对话模型灌进这两档。
        if (req.embeddingModelName() != null) {
            s.setEmbeddingModelName(validateTierModelForWrite("embedding", req.embeddingModelName()));
        }
        if (req.rerankModelName() != null) {
            s.setRerankModelName(validateTierModelForWrite("rerank", req.rerankModelName()));
        }
        // [W3-1] 压缩窗口上限 merge（null = 不覆盖；CC autoCompact.ts:40-46）
        if (req.autoCompactWindow() != null) s.setAutoCompactWindow(req.autoCompactWindow());
        // [V292] 后台向量化并发全局默认（PATCH 语义：null 不改）
        if (req.modelMaxConcurrency() != null) s.setModelMaxConcurrency(req.modelMaxConcurrency());
        // [V302 plan-approval] 计划审批卡「清空上下文」选项开关（null = 不改）
        if (req.showClearContextOnPlanAccept() != null) {
            s.setShowClearContextOnPlanAccept(req.showClearContextOnPlanAccept());
        }
        // [V321 peer-settings] 跨会话入站策略三态（省略 = 保持旧值；auto = 清列回 NULL；
        //   accept/hold/refuse = 设值；其它 → 400）。不能靠 PUT null 清列：本方法整体是
        //   「null = 不覆盖」的 merge 语义，必须显式哨兵 + update(entity, false) 显式写 NULL。
        boolean clearCrossSessionInbound = false;
        if (req.crossSessionInbound() != null) {
            String inbound = req.crossSessionInbound().trim();
            if ("auto".equals(inbound)) {
                s.setCrossSessionInbound(null);
                clearCrossSessionInbound = true;
            } else if ("accept".equals(inbound) || "hold".equals(inbound) || "refuse".equals(inbound)) {
                s.setCrossSessionInbound(inbound);
            } else {
                throw new ValidationException(
                    "crossSessionInbound 非法（允许 auto/accept/hold/refuse；auto = 清除配置，不落库）");
            }
        }

        // [V333 AFK] AskUserQuestion 超时档位（null = 不覆盖；值域对齐 CC askUserQuestionTimeout）。
        //   写侧 fail-loud：非法值 400，不静默折叠成 never（读侧才容错，见 AskUserAfkTimeout.parse）。
        if (req.askUserAfkTimeout() != null) {
            String afk = req.askUserAfkTimeout().trim();
            String canonical = null;
            for (com.nexusai.application.agent.permission.AskUserAfkTimeout t
                    : com.nexusai.application.agent.permission.AskUserAfkTimeout.values()) {
                if (t.wireValue().equalsIgnoreCase(afk)) {
                    canonical = t.wireValue();
                    break;
                }
            }
            if (canonical == null) {
                throw new ValidationException(
                    "askUserAfkTimeout 非法（允许 never/60s/5m/10m；never = 不自动继续）");
            }
            s.setAskUserAfkTimeout(canonical);
        }

        // [C-05 · OPD-CM5-C-05] autoMemoryDirectory 存 DB 列（V34 列 auto_memory_directory，
        // 前端"模型配置页-环境配置"可配置，对齐 CC 给默认值；null = 不覆盖）。
        // [C-1 · 实施阶段补充登记 4] 变更检测：仅当值实际变化才记录 changed（值相等 → 不
        // 触发 memoize 清理，避免无谓失效）。
        boolean autoMemoryDirChanged = false;
        if (req.autoMemoryDirectory() != null) {
            autoMemoryDirChanged = !Objects.equals(s.getAutoMemoryDirectory(), req.autoMemoryDirectory());
            s.setAutoMemoryDirectory(req.autoMemoryDirectory());
        }
        // [C-05] autoMemoryEnabled 也存 DB 列（V34 列 auto_memory_enabled，DB + 前端；null = 不覆盖）。
        if (req.autoMemoryEnabled() != null) s.setAutoMemoryEnabled(req.autoMemoryEnabled());
        // [V56 · 用户 2026-08-30 拍板] autoDreamEnabled 存 DB 列（V56 列 auto_dream_enabled，
        // 前端可配 + 默认开；null = 不覆盖）。弃用 settings.json 文件承载键——写侧经
        // BundledSkillEnabledGates.writeAutoMemoryToggles 只落 DB 列（不再写文件）。
        if (req.autoDreamEnabled() != null) s.setAutoDreamEnabled(req.autoDreamEnabled());

        // [websearch-ccalign V37] WebSearch 4 列 merge（null = 不覆盖；DB + 前端可配置）
        if (req.websearchEngine() != null) s.setWebsearchEngine(req.websearchEngine());
        // [保密 · 用户 2026-11-22「明文 apiKey 不能」] 读接口只回掩码 ⇒ 前端/旧客户端可能把
        //   `****abcd` 原样回传。掩码进来必须视为「不改」，否则真 key 被掩码覆盖（最典型的坑）。
        //   判据是显式哨兵（含 **** 或等于当前值的 mask），⛔ 不是「长度像不像」。
        //   空串仍按显式清空处理（前端「清空」按钮发的就是空串）。
        if (req.apiKey() != null && !isMaskedApiKeyForWrite(req.apiKey(), s.getApiKey())) {
            s.setApiKey(req.apiKey());
        }
        // [保密 2026-11-22] proxy 口令段同款哨兵：GET 回的是 user:****@host，掩码回传时替换回
        //   库中真口令（允许只改主机/端口），⛔ 绝不把 **** 存进库。明文仍只有服务端读链
        //   （WebSearchTool / WebFetchTool 直读 SettingsRecord）可见。
        if (req.proxy() != null) {
            s.setProxy(com.nexusai.infra.util.ApiKeyHasher
                .unmaskProxyPassword(req.proxy(), s.getProxy()));
        }
        if (req.websearchUseSmallModel() != null) s.setWebsearchUseSmallModel(req.websearchUseSmallModel());
        // [websearch-resid R-B] WebSearch 第 5 列 websearchBaseUrl merge（V38；null = 不覆盖，对齐既有 merge）
        if (req.websearchBaseUrl() != null) s.setWebsearchBaseUrl(req.websearchBaseUrl());
        // [websearch-domaincheck V39] 域预检端点 merge（null = 不覆盖，对齐既有 merge；空 → 跳过预检）
        if (req.websearchDomainCheckUrl() != null) s.setWebsearchDomainCheckUrl(req.websearchDomainCheckUrl());
        // [V102] WebFetch 抓取引擎 merge（null = 不覆盖；空/'builtin' → 内置本地抓取）
        if (req.webfetchEngine() != null) s.setWebfetchEngine(req.webfetchEngine());
        // [V103] 市场管理员模式 merge（null = 不覆盖；默认关 → 设置页不显示「市场管理」）
        if (req.marketAdminEnabled() != null) s.setMarketAdminEnabled(req.marketAdminEnabled());
        // [V254 外部渠道] channel 总开关 merge（null = 不覆盖，对齐既有 merge；默认关 → 通道消息不进）
        if (req.channelsEnabled() != null) s.setChannelsEnabled(req.channelsEnabled());
        // [V334] 权限中继总闸 merge（null = 不覆盖；DB 唯一权威，改完下一次权限判定即生效）
        if (req.channelsPermissionRelayEnabled() != null) {
            s.setChannelsPermissionRelayEnabled(req.channelsPermissionRelayEnabled());
        }
        // [V258 goal-checkin] 目标 check-in 间隔 merge（null = 不覆盖；0 合法 = 显式关闭）。
        //   负数是非法输入 —— fail-loud 拒绝，而不是静默当成「未配置」让用户以为改了。
        if (req.goalCheckinMinutes() != null) {
            if (req.goalCheckinMinutes() < 0) {
                throw new ValidationException("goalCheckinMinutes 不能为负数（0 = 关闭 check-in）");
            }
            s.setGoalCheckinMinutes(req.goalCheckinMinutes());
        }
        // [agent-swarms-setting V42] Agent Swarms 开关 merge（null = 不覆盖，对齐既有 merge；写库后尾部同步静态覆盖）
        if (req.agentSwarmsEnabled() != null) s.setAgentSwarmsEnabled(req.agentSwarmsEnabled());
        // [V259 external-agent] 子代理外部运行时 merge（null = 不覆盖）。
        //   ⚠️ defaultRuntime 非空时**必须**是目录里已知的 runtime：否则用户以为「配了默认」，
        //   实际派发时找不到可执行文件才失败 —— 那是更晚、更难归因的失败点。
        if (req.subagentExternalEnabled() != null) {
            s.setSubagentExternalEnabled(req.subagentExternalEnabled());
        }
        // ⛔ 清空这一支必须走 update(entity, **false**)，否则 DB 里会留着旧值。
        //   mybatis-flex update(entity) 默认忽略 null 字段（NOT_NULL 策略）⇒ subagent_default_runtime
        //   列被 SET 跳过 ⇒ 「改回内置」点了没反应，DB 永远停在 claude ⇒ 派发永远回落到 claude。
        //   （对齐 SettingsService.clearModelTier:406 / SessionService.setTeamContext:855 的同款写法。）
        boolean clearSubagentDefaultRuntime = false;
        if (req.subagentDefaultRuntime() != null) {
            String rt = req.subagentDefaultRuntime().trim();
            if (rt.isEmpty()) {
                s.setSubagentDefaultRuntime(null);   // 显式清空 = 回到「全内置」
                clearSubagentDefaultRuntime = true;
            } else if (com.nexusai.application.agent.subagent.external.ExternalRuntimeCatalog.find(rt) == null
                    && !com.nexusai.model.acp.AcpRuntimeConstants.RUNTIME.equalsIgnoreCase(rt)) {
                // ACP 是独立运行时（不进 ExternalRuntimeCatalog.PRESETS）⇒ 单点放行；
                // 其余未知 runtime 仍 400。
                throw new ValidationException("未知的外部运行时 '" + rt + "'，可选："
                        + com.nexusai.application.agent.subagent.external.ExternalRuntimeCatalog.presets()
                                .stream()
                                .map(com.nexusai.application.agent.subagent.external.ExternalRuntimeCatalog.RuntimePreset::runtime)
                                .collect(java.util.stream.Collectors.joining(", "))
                        + "、" + com.nexusai.model.acp.AcpRuntimeConstants.RUNTIME);
            } else {
                s.setSubagentDefaultRuntime(rt);
            }
        }
        // [V44] 全局默认权限模式 merge（null = 不覆盖，对齐既有 merge）：写侧 isSettable 校验——
        //   UI/HTTP 值必须在 6 值集合（default/plan/acceptEdits/bypassPermissions/dontAsk/auto），
        //   否则 fail-loud（ValidationException 400）而非静默折叠最严格 DEFAULT（列必须存 CC 串
        //   acceptEdits 而非枚举 name ACCEPT_EDITS，双防）。存 CC 串原样（round-trip 保真），非枚举 name。
        if (req.permissionMode() != null) {
            if (!PermissionMode.isSettable(req.permissionMode())) {
                throw new ValidationException(
                    "permissionMode 非法（允许 default/plan/acceptEdits/bypassPermissions/dontAsk/auto）");
            }
            s.setPermissionMode(req.permissionMode().trim());
        }
        // [V45] Yolo 分类器模型 merge（null = 不覆盖，对齐既有 merge；空白 → YoloClassifierImpl 主循环兜底）
        if (req.classifierModel() != null) s.setClassifierModel(req.classifierModel());
        // [V52 token-compact-fix B1-1] 压缩配置 12 列 merge（null = 不覆盖，对齐既有 merge；
        //   DB 列承载，前端「环境配置」可配；消费点经 CompactSettingsResolver 实时读，写库即生效）
        if (req.autoCompactEnabled() != null) s.setAutoCompactEnabled(req.autoCompactEnabled());
        if (req.reactiveCompactEnabled() != null) s.setReactiveCompactEnabled(req.reactiveCompactEnabled());
        if (req.contextCollapseEnabled() != null) s.setContextCollapseEnabled(req.contextCollapseEnabled());
        if (req.historySnipEnabled() != null) s.setHistorySnipEnabled(req.historySnipEnabled());
        if (req.smSessionMemoryEnabled() != null) s.setSmSessionMemoryEnabled(req.smSessionMemoryEnabled());
        if (req.smCompactEnabled() != null) s.setSmCompactEnabled(req.smCompactEnabled());
        if (req.cachedMicrocompactEnabled() != null) s.setCachedMicrocompactEnabled(req.cachedMicrocompactEnabled());
        if (req.timeBasedMcEnabled() != null) s.setTimeBasedMcEnabled(req.timeBasedMcEnabled());
        if (req.timeBasedMcGapMinutes() != null) s.setTimeBasedMcGapMinutes(req.timeBasedMcGapMinutes());
        if (req.timeBasedMcKeepRecent() != null) s.setTimeBasedMcKeepRecent(req.timeBasedMcKeepRecent());
        if (req.disableCompact() != null) s.setDisableCompact(req.disableCompact());
        if (req.disableAutoCompact() != null) s.setDisableAutoCompact(req.disableAutoCompact());
        // [V54 token-compact-fix B1-1 续] 压缩数值 11 列 merge（null = 不覆盖，对齐既有 merge；
        //   DB 列承载，前端「环境配置」可配；消费点经 CompactSettingsResolver 实时读，写库即生效）
        if (req.cachedMicrocompactTriggerThreshold() != null) s.setCachedMicrocompactTriggerThreshold(req.cachedMicrocompactTriggerThreshold());
        if (req.cachedMicrocompactKeepRecent() != null) s.setCachedMicrocompactKeepRecent(req.cachedMicrocompactKeepRecent());
        if (req.smMinTokens() != null) s.setSmMinTokens(req.smMinTokens());
        if (req.smMinTextBlockMessages() != null) s.setSmMinTextBlockMessages(req.smMinTextBlockMessages());
        if (req.smMaxTokens() != null) s.setSmMaxTokens(req.smMaxTokens());
        if (req.smMinimumMessageTokensToInit() != null) s.setSmMinimumMessageTokensToInit(req.smMinimumMessageTokensToInit());
        if (req.smMinimumTokensBetweenUpdate() != null) s.setSmMinimumTokensBetweenUpdate(req.smMinimumTokensBetweenUpdate());
        if (req.smToolCallsBetweenUpdates() != null) s.setSmToolCallsBetweenUpdates(req.smToolCallsBetweenUpdates());
        if (req.maxConsecutiveAutocompactFailures() != null) s.setMaxConsecutiveAutocompactFailures(req.maxConsecutiveAutocompactFailures());
        if (req.maxPtlRetries() != null) s.setMaxPtlRetries(req.maxPtlRetries());
        if (req.maxCompactStreamingRetries() != null) s.setMaxCompactStreamingRetries(req.maxCompactStreamingRetries());
        // [V55 fix-transcript-nudge] snip nudge 阈值 merge（null = 不覆盖；V55 列
        //   snip_nudge_threshold，前端「环境配置」可配；消费点 CompactSettingsResolver 实时读，写库即生效）
        // [snip-nudge-percent 2026-09-13] 语义由「消息数」改为「上下文剩余百分比」，值域 1..100。
        //   越界 fail-loud（ValidationException → 400）而非静默回落 —— 否则用户看到 900 存进去了、
        //   系统实际用默认 30，属静默失败（规则十二）。
        //   0 亦按非法处理：旧语义里 ≤0 = 未配置，若让 0 合法（= 只在剩余 0% 时提示）会静默翻转行为；
        //   关闭 nudge 请用 settings.history_snip_enabled。
        if (req.snipNudgeThreshold() != null) {
            Integer v = req.snipNudgeThreshold();
            if (v < 1 || v > 100) {
                throw new ValidationException(
                    "snipNudgeThreshold 非法（有效域 1..100，单位=上下文剩余百分比；关闭 nudge 请用 history_snip_enabled）");
            }
            s.setSnipNudgeThreshold(v);
        }
        // [prompt-align G0-02 V56] 提示词对齐门控 11 列 merge（null = 不覆盖，对齐既有 merge；
        //   DB 列承载，前端「环境配置」可配；消费点经 PromptAlignSettingsResolver 实时读，写库即生效）
        //   ⚠️ 已退役的 deferred_tools_delta_enabled（V77 DROP COLUMN）不在 merge 集内。
        if (req.taskReminderEnabled() != null) s.setTaskReminderEnabled(req.taskReminderEnabled());
        if (req.systemPromptBoundaryEnabled() != null) s.setSystemPromptBoundaryEnabled(req.systemPromptBoundaryEnabled());
        if (req.proactiveEnabled() != null) s.setProactiveEnabled(req.proactiveEnabled());
        if (req.coordinatorModeEnabled() != null) s.setCoordinatorModeEnabled(req.coordinatorModeEnabled());
        if (req.skillSearchIntentEnabled() != null) s.setSkillSearchIntentEnabled(req.skillSearchIntentEnabled());
        if (req.scratchpadEnabled() != null) s.setScratchpadEnabled(req.scratchpadEnabled());
        if (req.frcEnabled() != null) s.setFrcEnabled(req.frcEnabled());
        if (req.agentMainThreadEnabled() != null) s.setAgentMainThreadEnabled(req.agentMainThreadEnabled());
        if (req.verifyPlanReminderEnabled() != null) s.setVerifyPlanReminderEnabled(req.verifyPlanReminderEnabled());
        if (req.language() != null) s.setLanguage(req.language());
        if (req.outputStyle() != null) s.setOutputStyle(req.outputStyle());
        // [V61 插件配置 DB 化] 插件双读配置 2 列 merge（null = 不覆盖，对齐既有 merge；
        //   DB 列承载，前端「插件设置 / 插件管理页」可配）：
        //   enabledPlugins → Map 序列化 JSON 文本落 enabled_plugins 列（前端插件管理页写，
        //   InstalledPluginsManager 读链 DB 优先）；pluginClaudeFallback → 0/1 落
        //   plugin_claude_fallback 列（原 yml nexusai.feature.plugin-claude-fallback 迁移 DB）。
        if (req.enabledPlugins() != null) s.setEnabledPlugins(toJson(req.enabledPlugins()));
        if (req.pluginClaudeFallback() != null) s.setPluginClaudeFallback(req.pluginClaudeFallback());
        // [V72 provider-custom-headers D6 · 2026-09-13 补] allowDynamicHeaderValues merge
        //   （null = 不覆盖，对齐既有 merge 的 PATCH 语义；V72 列 allow_dynamic_header_values，
        //   前端「设置 · 高级」可配。消费点：ProviderHeaderInjector.gateEnabled 经
        //   SettingsService.readDbAllowDynamicHeaderValues 实时读 —— 写库即生效，无需重启）。
        //   ⚠️ 缺这一分支 = PUT 的新值被静默丢弃（Spring Boot 默认 FAIL_ON_UNKNOWN_PROPERTIES=false，
        //   前端传了也不报错）——「点了等于没点」的另一半。
        if (req.allowDynamicHeaderValues() != null) s.setAllowDynamicHeaderValues(req.allowDynamicHeaderValues());
        // [V100 stream-idle-watchdog] streamIdleTimeoutMs merge（V100 列 stream_idle_timeout_ms；
        //   null = 不覆盖；消费方 StreamIdleWatchdogSettings 每次实时读；有效下限 300000 在消费点钳制）
        if (req.streamIdleTimeoutMs() != null) s.setStreamIdleTimeoutMs(req.streamIdleTimeoutMs());

        // [IMP-MV2-16 + V56] auto-memory/auto-dream 开关写链：
        //   autoMemoryEnabled → DB 列（V34 auto_memory_enabled）+ settings.json 双写（[C-05] DB 为主，
        //   文件承载兼容读链回落）；autoDreamEnabled → [V56 · 用户 2026-08-30 拍板] 仅 DB 列
        //   （V56 auto_dream_enabled，默认开），弃用 settings.json 文件承载（不再写 autoDreamEnabled）。
        //   上方两处 merge 已直接落 DB 列；writeAutoMemoryToggles 内 DB 写为幂等双写（对齐既有
        //   autoMemory 先例），文件写仅 autoMemoryEnabled。
        if (req.autoMemoryEnabled() != null || req.autoDreamEnabled() != null) {
            BundledSkillEnabledGates.writeAutoMemoryToggles(
                req.autoMemoryEnabled(), req.autoDreamEnabled());
        }

        // ⚠️ 清空「默认外部运行时」时必须 ignoreNulls=false 显式写 NULL（对齐 clearModelTier:406）。
        //   默认 update(entity) 忽略 null 字段 ⇒ subagent_default_runtime 列被 SET 跳过
        //   ⇒ 用户点「改回内置」没反应，DB 留着旧 runtime ⇒ 派发永远回落到它。
        //   ⛔ 不能用「稀疏 patch + updateByQuery(patch,false,qw)」：false 会把 patch 所有 null 字段
        //   写 NULL，settings 里 NOT NULL 列（theme/font_size/accent/…）会炸 ⇒ 用完整实体 s。
        //   [V321] crossSessionInbound 的显式 auto（清列回 NULL）走同一条 ignoreNulls=false 路径。
        if (clearSubagentDefaultRuntime || clearCrossSessionInbound) {
            settingsMapper.update(s, false);
        } else {
            settingsMapper.update(s);
        }

        // [C-1 · 实施阶段补充登记 4 · memoize 冻结] autoMemoryDirectory 运行期变更 → 清 AutoMemPaths
        // memoize 缓存：getAutoMemPath 按 projectRoot 槽缓存（AutoMemPaths#autoMemPathCache，对齐 CC
        // paths.ts:223-235 lodash memoize + paths.ts:216-221 "settings 会话稳定、变更需 cache.clear"），
        // 生产 @Bean 单例（ToolRegistrationConfig.autoMemPaths）跨会话持有——前端运行期改 DB 列后不
        // clearCache 则单例保持旧路径至 JVM 重启（主会话路径每 prompt 新建实例正确）。DB+前端运行时
        // 配置（C-05）为 Java 特有源，故在 update 检测变更时补清理（对齐 CC 真源，不引入兼容层）。
        if (autoMemoryDirChanged && autoMemPaths != null) {
            autoMemPaths.clearCache();
            if (log.isInfoEnabled()) {
                log.info("[SettingsService] autoMemoryDirectory 变更，已清 AutoMemPaths memoize 缓存，运行期新路径立即生效");
            }
        }

        // [IMPL-10] DEL-CCE-03: ConfigChange 后置发射已删除 — CC ConfigChange 由 settings
        //   文件 watcher 前置触发（changeDetector.ts:289-301，blocked → 跳过 fanOut）；
        //   REST 更新后的快照刷新由下方 updateHooksConfigSnapshot（IMPL-08 applySettingsChange
        //   等价调用点）承担。
        // [IMPL-08 D8-1] 对齐 CC applySettingsChange.ts:42 — settings 更新后刷新
        //   hooks 配置快照（多来源重读 + 快照刷新，运行中配置变更生效，不重启）
        if (hooksConfigLoader != null) {
            try {
                hooksConfigLoader.updateHooksConfigSnapshot();
            } catch (Exception e) {
                // best-effort, 不影响主流程
            }
        }

        // [agent-swarms-setting V42 + agent-swarms-global] 写库后同步静态覆盖标志（兼容 POJO 单测契约）：
        //   生产权威源为 @PostConstruct 安装的实时 DB 读源（每次读 DB，source 优先，前端改开关即生效）；
        //   此处 override 仅在 POJO（无 Spring → source 未安装）回落生效。保留调用零行为变化。
        SettingsDto dto = toDto(s);
        TaskSystemConfig.setAgentSwarmsSettingsOverride(dto.agentSwarmsEnabled());
        return dto;
    }

    // ============== 模型档位清空（DELETE 语义 · 与 update 的 merge 契约相反） ==============

    /**
     * 清除<b>单个</b>模型档位的绑定（把对应列置 NULL）。
     *
     * <p><b>为什么必须独立于 update</b>：{@link #update} 的 merge 契约是「{@code null} = 不覆盖」
     * （前端传 {@code null} 表示「这次别动这个字段」）⇒ 用 PUT <b>无法</b>表达「把字段清空」。
     * 清空与覆盖<b>语义相反</b>，混在同一条通道里必然出 bug，故独立成 DELETE 端点。
     *
     * <p><b>幂等</b>：档位本就未配置时直接返回当前 DTO，不报错、不写库。
     *
     * @param role 档位（{@link com.nexusai.model.settings.dto.ModelTierRole}）；null → 抛 ValidationException
     * @return 清空后的 settings DTO（前端经 mergeSettings 合并回 state）
     */
    public SettingsDto clearModelTier(ModelTierRole role) {
        if (role == null) {
            throw new ValidationException("档位非法（允许 " + String.join("/", ModelTierRole.wireNames()) + "）");
        }
        SettingsRecord s = settingsMapper.selectOneById(SINGLETON_ID);
        if (s == null) throw new NotFoundException("Settings row not found (id=" + SINGLETON_ID + ")");

        String old = readTierValue(s, role);
        if (old == null || old.isBlank()) {
            // 幂等：本就未配置 → 不写库（避免无谓 UPDATE + updated_at 抖动）
            if (log.isInfoEnabled()) {
                log.info("[SettingsService] 清除模型档位 {}：本就未配置，无需写库", role.wire());
            }
            return toDto(s);
        }

        writeTierValue(s, role, null);
        // ⚠️ 必须 update(s, false) —— ignoreNulls=false **显式写 NULL**：
        //   mybatis-flex update(entity) 默认忽略 null 字段（NOT_NULL 策略）⇒ 目标列会被 SET 跳过
        //   ⇒ DB 残留原值，「清除」根本没生效（实测：DELETE 返回已清空，回读 DB 仍是旧值）。
        //   对齐 SessionService.setTeamContext:755-762 的清空写法。
        //   ⚠️ 不能用「稀疏 patch + updateByQuery(patch,false,qw)」：false 会把 patch 所有 null 字段
        //   写 NULL，settings 里非空约束列会炸 ⇒ 这里用 selectOneById 出来的**完整实体**，
        //   只置目标列为 null，其余列保留 DB 原值。
        settingsMapper.update(s, false);
        if (log.isInfoEnabled()) {
            log.info("[SettingsService] 清除模型档位 {}：原值 {} → NULL（已落库）", role.wire(), old);
        }
        SettingsDto dto = toDto(s);
        TaskSystemConfig.setAgentSwarmsSettingsOverride(dto.agentSwarmsEnabled());
        return dto;
    }

    /**
     * 清除<b>全部</b>模型档位的绑定（前端「一键清除全部已配置的模型」）。
     *
     * <p>逐档位判定「原本有值才置 NULL」→ 只写真正变了的列，且返回值精确反映清空结果。
     * 全部本就未配置时<b>不写库</b>（幂等）。
     *
     * <p>[V340] 语义沿用「清除全部档位」：{@code embedding} / {@code rerank} 两档
     * <b>也会被清空</b>（遍历 {@link ModelTierRole#values()}）。清空后检索模型解析退回
     * kb_config → autoPick，不会断检索。
     *
     * @return 清空后的 settings DTO
     */
    public SettingsDto clearAllModelTiers() {
        SettingsRecord s = settingsMapper.selectOneById(SINGLETON_ID);
        if (s == null) throw new NotFoundException("Settings row not found (id=" + SINGLETON_ID + ")");

        int cleared = 0;
        for (ModelTierRole role : ModelTierRole.values()) {
            String old = readTierValue(s, role);
            if (old != null && !old.isBlank()) {
                writeTierValue(s, role, null);
                cleared++;
            }
        }
        if (cleared > 0) {
            // ⚠️ update(s, false) —— ignoreNulls=false 显式写 NULL（理由同 clearModelTier：
            //   默认 update(entity) 忽略 null 字段 ⇒ 清空列被跳过 ⇒ DB 残留旧值）。
            settingsMapper.update(s, false);
            if (log.isInfoEnabled()) {
                log.info("[SettingsService] 一键清除全部模型档位：已清空 {} 个档位（已落库）", cleared);
            }
        } else {
            if (log.isInfoEnabled()) {
                log.info("[SettingsService] 一键清除全部模型档位：全部本就未配置，无需写库");
            }
        }
        SettingsDto dto = toDto(s);
        TaskSystemConfig.setAgentSwarmsSettingsOverride(dto.agentSwarmsEnabled());
        return dto;
    }

    /** 读档位列当前值（null = 未配置）。 */
    private static String readTierValue(SettingsRecord s, ModelTierRole role) {
        switch (role) {
            case MAIN: return s.getMainModelName();
            case FAST: return s.getFastModelName();
            case STRONG: return s.getStrongModelName();
            case MEDIUM: return s.getMediumModelName();
            case WEAK: return s.getWeakModelName();
            case SUBAGENT: return s.getSubagentModelName();
            case FALLBACK: return s.getFallbackModelName();
            case MULTIMODAL: return s.getMultimodalModelName();
            case TTS: return s.getTtsModelName();
            case ASR: return s.getAsrModelName();
            // [V340] 向量/重排档位（读取链：档位 → kb_config → autoPick）
            case EMBEDDING: return s.getEmbeddingModelName();
            case RERANK: return s.getRerankModelName();
            case CLASSIFIER: return s.getClassifierModel();
            default: return null;
        }
    }

    /** 写档位列（value = null ⇒ 置 NULL）。 */
    private static void writeTierValue(SettingsRecord s, ModelTierRole role, String value) {
        switch (role) {
            case MAIN: s.setMainModelName(value); break;
            case FAST: s.setFastModelName(value); break;
            case STRONG: s.setStrongModelName(value); break;
            case MEDIUM: s.setMediumModelName(value); break;
            case WEAK: s.setWeakModelName(value); break;
            case SUBAGENT: s.setSubagentModelName(value); break;
            case FALLBACK: s.setFallbackModelName(value); break;
            case MULTIMODAL: s.setMultimodalModelName(value); break;
            case TTS: s.setTtsModelName(value); break;
            case ASR: s.setAsrModelName(value); break;
            // [V340] 向量/重排档位
            case EMBEDDING: s.setEmbeddingModelName(value); break;
            case RERANK: s.setRerankModelName(value); break;
            case CLASSIFIER: s.setClassifierModel(value); break;
            default: throw new ValidationException("档位非法（未知 role: " + role + "）");
        }
    }

    /**
     * [V340 模型档位 · 向量/重排] 写入校验：值必须解析到存在且类型匹配的模型行。
     *
     * <p>类型门：{@code models.type} 必须等于 {@code expectedType}（embedding / rerank）——
     * 「一键配置」批量写或前端误绑对话模型时 fail loud（400），⛔ 静默存坏值
     * （否则检索侧会带着错误类型的模型直接报错）。
     *
     * <p>Mapper 未装配（POJO 单测）⇒ 跳过校验直接返回原值（与既有 POJO 测试 seam 一致）。
     *
     * @param expectedType {@code embedding} / {@code rerank}
     * @param fullName     档位值（全名 providerName/modelName 或裸名）
     * @return 原值（校验通过）；非法 → {@link ValidationException}
     */
    private String validateTierModelForWrite(String expectedType, String fullName) {
        if (fullName.isBlank()) {
            return fullName;
        }
        if (tierModelMapper == null || tierProviderMapper == null) {
            if (log.isDebugEnabled()) {
                log.debug("[SettingsService] [V340] 档位写校验跳过（mapper 未装配）: {}={}", expectedType, fullName);
            }
            return fullName;
        }
        com.nexusai.repository.provider.entity.ModelRecord row =
            com.nexusai.infra.llm.ModelNameResolver.resolve(tierModelMapper, tierProviderMapper, fullName.trim());
        if (row == null) {
            throw new ValidationException("档位模型不存在：" + fullName + "（未启用/未匹配到 models 行）");
        }
        String actual = row.getType() == null ? "" : row.getType().trim();
        if (!expectedType.equalsIgnoreCase(actual)) {
            throw new ValidationException("档位模型类型不符：" + fullName + " 的 type=" + actual
                + "，该档位只接受 type=" + expectedType + " 的模型");
        }
        return fullName;
    }

    /** [agent-swarms-global] 实时读 settings 单例行 agentSwarmsEnabled（全局配置，每次调用读 DB）。行缺失/异常 → null（不覆盖 CC 原链）。 */
    private Boolean readDbAgentSwarmsEnabled() {
        try {
            SettingsRecord s = settingsMapper.selectOneById(SINGLETON_ID);
            return s == null ? null : s.getAgentSwarmsEnabled();
        } catch (Exception e) {
            if (log.isWarnEnabled()) {
                log.warn("[SettingsService] 实时读 settings.agentSwarmsEnabled 失败，回落 null（不覆盖 CC 原判定链）: {}", e.toString());
            }
            return null;
        }
    }

    /**
     * [provider-custom-headers D6] {@code allow_dynamic_header_values} 实时读源
     * （与 {@link #readDbAgentSwarmsEnabled} 同款：<b>不缓存</b>，前端 PUT 后下一轮即生效）。
     *
     * <p>被 {@code DynamicHeaderExpander.expand(..., gateEnabled)} 的 gate 消费：true → 值里的
     * {@code ${session_id}} 按请求展开为真会话 ID；false → 落兜底常量
     * {@link com.nexusai.infra.llm.DynamicHeaderExpander#STATIC_FALLBACK}（不丢弃该 header）。
     *
     * <p><b>默认开（D6）</b>：行缺失、列 NULL 都视为 <b>true</b> —— provider 表单里配完占位符
     * 即刻生效，无需再进设置。gate-off 在本仓只可能是用户主动关闭。
     *
     * <p><b>异常也回落 true（fail-open）</b>：读不到配置时按默认值走，不让一次 DB 抖动把本该
     * 展开的亲和 header 静默改成常量（规则十二：默认值即语义，异常不得反转它）。
     * 这一点与 {@code readDbAgentSwarmsEnabled} 回落 null 的形状不同 —— 那边 null 是
     * 「不覆盖 CC 原判定链」的有效值，这边没有覆盖链，gate 只能是布尔。
     *
     * <p><b>已接线</b>：读源由本类 {@code @PostConstruct}
     * {@link #bridgeAllowDynamicHeaderValuesSource()} 安装到
     * {@link com.nexusai.infra.llm.ProviderHeaderInjector} 的 {@code installGateSource(...)}
     * （本仓「static 代码要读 DB settings」的既有范式）。消费链：
     * {@code ProviderHeaderInjector.apply(...)} 内调 {@code gateEnabled()} 读本方法，而 {@code apply}
     * 由 {@code AnthropicSdkProvider.buildClient} / {@code OpenAiSdkProvider.buildClient} 调用 ——
     * 即 buildClient 路径上每请求实时读（该 provider 未配 extraHeaders 时 {@code apply} 空值早返回，
     * 不会读到 gate）。不缓存 —— 与 {@link #readDbAgentSwarmsEnabled} 同款，前端 PUT 后下一轮即生效。
     *
     * @return true = 按会话展开占位符（默认）；false = 用户显式关闭
     */
    public boolean readDbAllowDynamicHeaderValues() {
        try {
            SettingsRecord s = settingsMapper.selectOneById(SINGLETON_ID);
            // 行缺失 / 列 NULL → 默认开（D6）。注意顺序：先判 null 再拆箱，避免 NPE。
            if (s == null || s.getAllowDynamicHeaderValues() == null) {
                return true;
            }
            return s.getAllowDynamicHeaderValues();
        } catch (Exception e) {
            if (log.isWarnEnabled()) {
                log.warn("[SettingsService] 实时读 settings.allowDynamicHeaderValues 失败，回落默认 true（默认开，不因读失败而关闭）: {}", e.toString());
            }
            return true;
        }
    }

    /**
     * [V334] 渠道能力门 {@code channels_enabled} 实时读源（DB 唯一权威，默认<b>开</b>）。
     *
     * <p>被 {@code ChannelNotificationGate} 的门序[2] runtime 消费。语义（用户 2026-11-22 裁定）：
     * <ul>
     *   <li>DB 列有值（0/1）→ 该值即权威（前端「环境配置 → 权限与协作」显式开/关）；</li>
     *   <li>DB 行缺失 / 列 NULL → <b>开</b>（默认开）；</li>
     *   <li>读取抛异常 → <b>开</b>（默认值；不因一次 DB 抖动反转「默认开」）。</li>
     * </ul>
     *
     * <p>⛔ 不再回落到 yml {@code nexusai.mcp.channels-enabled}：V334 起 DB 是唯一权威
     * （用户：「后期远程可以直接改数据库」）。yml 键保留只为兼容旧配置文件，不参与判定。
     *
     * <p><b>不缓存</b>：前端 PUT 后下一次判定即生效。
     */
    public Boolean readDbChannelsEnabled() {
        try {
            SettingsRecord s = settingsMapper.selectOneById(SINGLETON_ID);
            if (s == null || s.getChannelsEnabled() == null) {
                return Boolean.TRUE;
            }
            return s.getChannelsEnabled();
        } catch (Exception e) {
            if (log.isWarnEnabled()) {
                log.warn("[SettingsService] 实时读 settings.channelsEnabled 失败，按默认开处理: {}",
                    e.toString());
            }
            return Boolean.TRUE;
        }
    }

    /**
     * [V334] 权限中继总闸 {@code channels_permission_relay_enabled} 实时读源（默认<b>开</b>）。
     *
     * <p>对齐 CC {@code isChannelPermissionRelayEnabled()}（tengu_harbor_permissions）。
     * <ul>
     *   <li>列 NULL / 行缺失 → <b>开</b>（默认开）；</li>
     *   <li>列 0 → 关（用户显式关闭优先于默认）；</li>
     *   <li>读取抛异常 → <b>关</b>（fail-closed：读不到配置时宁可不推送审批，也不越权镜像）。</li>
     * </ul>
     *
     * <p>⛔ 它只是「允许」：真正推送还要求 {@link #readDbChannelsEnabled()} 也开、且该会话已绑定渠道。
     */
    public boolean readDbChannelsPermissionRelayEnabled() {
        try {
            SettingsRecord s = settingsMapper.selectOneById(SINGLETON_ID);
            if (s == null || s.getChannelsPermissionRelayEnabled() == null) {
                return true;
            }
            return Boolean.TRUE.equals(s.getChannelsPermissionRelayEnabled());
        } catch (Exception e) {
            if (log.isWarnEnabled()) {
                log.warn("[SettingsService] 实时读 settings.channelsPermissionRelayEnabled 失败，按关处理 "
                    + "（fail-closed，不越权镜像审批）: {}", e.toString());
            }
            return false;
        }
    }

    // ============== helpers ==============

    /**
     * [V298] {@code http_proxy} 实时读源 —— <b>LLM 专用出站代理</b>（ChatGPT 登录 + 对话）。
     *
     * <p>被 {@link com.nexusai.infra.llm.OutboundProxy#endpoint()} 每请求读取（由本类
     * {@code @PostConstruct} {@link #bridgeHttpProxySource()} 安装）⇒ 前端「记住」后
     * 下一次出站即生效，不用重启。
     *
     * <p>返回值<b>三态</b>（不可折叠，否则「留空 = 直连」会失效）：
     * <ul>
     *   <li>{@code null} —— 列 NULL = <b>未配置</b> ⇒ 调用方回落环境变量，再回落直连；</li>
     *   <li>{@code ""} —— 列空串 = <b>用户显式选择直连</b> ⇒ 调用方<b>不得</b>再回落环境变量
     *       （否则机器上残留 {@code HTTPS_PROXY} 会让「留空」静默变回代理）；</li>
     *   <li>非空 —— 该代理地址。</li>
     * </ul>
     * 读库异常 → <b>null + warn</b>（不抛）：不让一次 DB 抖动把已经能用的直连/代理链路打死。
     *
     * <p>⛔ 只有 LLM 走本方法；WebSearch / WebFetch 的代理是 {@code settings.proxy}（V37），
     * 两条通道互不影响。
     */
    public String readDbHttpProxy() {
        try {
            SettingsRecord s = settingsMapper.selectOneById(SINGLETON_ID);
            if (s == null) {
                return null;
            }
            String v = s.getHttpProxy();
            return v == null ? null : (v.isBlank() ? "" : v.trim());
        } catch (Exception e) {
            if (log.isWarnEnabled()) {
                log.warn("[SettingsService] 实时读 settings.httpProxy 失败，回落环境变量/直连: {}", e.toString());
            }
            return null;
        }
    }

    /**
     * [V298] 写 {@code http_proxy}（LLM 专用出站代理）。
     *
     * <p><b>三态落库</b>：{@code null} → NULL（未配置，回落环境变量）；
     * 空串/空白 → <b>空串</b>（显式直连，压过环境变量）；非空 → trim 后存入。
     * 必须用 {@code update(entity, false)}，因为 mybatis-flex {@code update(entity)} 默认
     * NOT_NULL 策略会跳过 null 字段 ⇒ 用户「留空保存」根本清不掉旧代理
     * （同 {@link #clearModelTier(ModelTierRole)} 的写法与教训）。
     *
     * @param proxy 形如 {@code http://127.0.0.1:7897}；null = 未配置；空串 = 直连
     */
    public void writeDbHttpProxy(String proxy) {
        SettingsRecord s = settingsMapper.selectOneById(SINGLETON_ID);
        if (s == null) {
            throw new NotFoundException("Settings row not found (id=" + SINGLETON_ID + ")");
        }
        String normalized;
        if (proxy == null) {
            normalized = null;
        } else if (proxy.isBlank()) {
            // 显式直连哨兵：空串 ≠ NULL（NULL 会回落环境变量，空串不会）
            normalized = "";
        } else {
            normalized = proxy.trim();
        }
        s.setHttpProxy(normalized);
        settingsMapper.update(s, false);
        if (log.isInfoEnabled()) {
            // [保密 2026-11-22] 日志同样不得出现代理口令：只打掩码形态
            log.info("[SettingsService] LLM 出站代理已落库: {}",
                normalized == null ? "NULL（未配置）"
                    : (normalized.isEmpty() ? "空串（显式直连）"
                        : com.nexusai.infra.util.ApiKeyHasher.maskProxyPassword(normalized)));
        }
    }

    /**
     * [V258 goal-checkin] 实时读目标 check-in 间隔（分钟）· 供 {@code GoalCheckinScheduler} 消费。
     *
     * <p><b>为什么不缓存</b>：用户改完「设置→高级」后，下一次定时器 tick 就该用新值 ——
     * 与 {@link #readDbChannelsEnabled} 同款（前端 PUT 后下一条即生效）。
     *
     * <p><b>fail-soft</b>：读失败 → null（= 未配置 → {@code GoalCheckinConfig} 用默认 30 分钟）。
     * 不因读失败而反转成「关闭」—— 那会让一次 DB 抖动静默停掉所有 check-in。
     *
     * @return 配置的分钟数；null = 未配置（调用方回落默认值）
     */
    public Integer readDbGoalCheckinMinutes() {
        try {
            SettingsRecord s = settingsMapper.selectOneById(SINGLETON_ID);
            return s == null ? null : s.getGoalCheckinMinutes();
        } catch (Exception e) {
            if (log.isWarnEnabled()) {
                log.warn("[SettingsService] 实时读 settings.goalCheckinMinutes 失败，"
                    + "回落 GoalCheckinConfig 默认 30 分钟（不因读失败而关闭 check-in）: {}", e.toString());
            }
            return null;
        }
    }

    /**
     * [V293 ingest-concurrency] 读入库六池并发配置的原始 JSON 文本。
     *
     * <p>返回 {@code null} = 未配置（列 NULL/空 / 行缺失 / 读库异常）→ 调用方回落 yml。
     * <b>不解析、不做默认值填充</b>：解析与 merge 都在
     * {@code com.nexusai.kb.app.ingest.IngestConcurrencyConfig} 里，避免出现两套字段口径。
     *
     * <p>不缓存：{@code PUT /api/v1/settings/ingest-concurrency} 后下一次 GET/热调即读到新值。
     */
    public String readIngestConcurrencyConfig() {
        try {
            SettingsRecord s = settingsMapper.selectOneById(SINGLETON_ID);
            if (s == null) {
                return null;
            }
            String json = s.getIngestConcurrencyConfig();
            return json == null || json.isBlank() ? null : json;
        } catch (Exception e) {
            if (log.isWarnEnabled()) {
                log.warn("[SettingsService] 实时读 settings.ingestConcurrencyConfig 失败，回落 yml 默认: {}",
                    e.toString());
            }
            return null;
        }
    }

    /**
     * [V293 ingest-concurrency] 写入入库六池并发配置（完整 JSON 文本）。
     *
     * <p>调用方（Controller）负责校验与 merge，这里只做「整份替换」。
     * 用完整实体 + 默认 {@code update(entity)}：目标值非 null，NOT_NULL 策略不影响；
     * 其它列保持 DB 原值（不会因 null 被置空）。
     *
     * @param json 完整配置 JSON（⛔ 不接受 null —— 清空请走后续独立语义，当前不需要）
     */
    public void updateIngestConcurrencyConfig(String json) {
        SettingsRecord s = settingsMapper.selectOneById(SINGLETON_ID);
        if (s == null) {
            throw new NotFoundException("Settings row not found (id=" + SINGLETON_ID + ")");
        }
        s.setIngestConcurrencyConfig(json);
        settingsMapper.update(s);
        if (log.isInfoEnabled()) {
            log.info("[SettingsService] 入库并发配置已落库: {}", json);
        }
    }

    /**
     * [V295] 读 MCP 启动预取全局总闸。
     *
     * @return DB 值；null = 从未配置 → 调用方回落 yml {@code nexusai.mcp.prefetch-on-startup}
     */
    public Boolean readMcpPrefetchOnStartup() {
        SettingsRecord s = settingsMapper.selectOneById(SINGLETON_ID);
        return s == null ? null : s.getMcpPrefetchOnStartup();
    }

    /**
     * [V295] 写 MCP 启动预取全局总闸（下一次应用启动生效；运行中的进程不重连）。
     *
     * @param enabled true = 启动时自动连接 auto_start 的 server
     */
    public void updateMcpPrefetchOnStartup(boolean enabled) {
        SettingsRecord s = settingsMapper.selectOneById(SINGLETON_ID);
        if (s == null) {
            throw new NotFoundException("Settings row not found (id=" + SINGLETON_ID + ")");
        }
        s.setMcpPrefetchOnStartup(enabled);
        settingsMapper.update(s);
        if (log.isInfoEnabled()) {
            log.info("[SettingsService] MCP 启动预取总闸已落库: {}", enabled);
        }
    }

    // ══════════════ 知识库域配置：已全部迁出 → KbConfigService ══════════════
    //
    // ⭐ 用户 2026-11-05 最终裁定：「8 个 kb_* 字段全部搬到 kb_config，settings 一个不留」。
    //    V273 已经把列 DROP 掉，对应字段也从 SettingsRecord 移除。
    //
    //    原方法 → 新去处：
    //      readKbModelConfig / updateKbModelConfig   → KbConfigService#readModelConfig / #updateModelConfig
    //      readKbRetrieverEngine / updateKbRetrieverEngine → KbConfigService#readRetrieverEngine / #updateRetrieverEngine
    //      readDefaultStorageBackendId / updateDefaultStorageBackendId → KbConfigService 同名方法
    //      readKbMemory* / updateKbMemoryConfig      → KbConfigService#readMemory* / #updateMemoryConfig
    //
    //    ⚠️ 这里不要留「兼容转发」的壳：留着就会有人继续调，settings 与 kb_config 两份口径再次分叉，
    //       而那正是这次搬迁要根除的问题。

    private static SettingsDto toDto(SettingsRecord s) {
        return new SettingsDto(
            s.getTheme() != null ? Theme.valueOf(s.getTheme()) : null,
            s.getFontSize() != null ? FontSize.valueOf(s.getFontSize()) : null,
            s.getAccent(),
            s.getAnimationsEnabled(),
            s.getMainModelName(),
            s.getFastModelName(),
            // [W2-2] 档位四字段透出（weak/medium/strong/subagent，可空）
            s.getWeakModelName(),
            s.getMediumModelName(),
            s.getStrongModelName(),
            s.getSubagentModelName(),
            // [F4] 回落模型透出（可空）
            s.getFallbackModelName(),
            // [TN1] 多模态/TTS/ASR 档位透出（可空；使用先不使用）
            s.getMultimodalModelName(),
            s.getTtsModelName(),
            s.getAsrModelName(),
            // [W3-1] 压缩窗口上限透出（可空；V26 列 auto_compact_window）
            s.getAutoCompactWindow(),
            // [C-05] autoMemoryDirectory DB 列透出（V34 列 auto_memory_directory；未配置 → null =
            //   AutoMemPaths per-project 默认计算，对齐 CC 给默认值）
            s.getAutoMemoryDirectory(),
            // [C-05] autoMemoryEnabled DB 列优先（V34 列 auto_memory_enabled，前端可配主通道）；
            //   DB 未配置 → 回落 settings.json 文件真值（BundledSkillEnabledGates 读链 DB 优先）
            s.getAutoMemoryEnabled() != null
                ? s.getAutoMemoryEnabled()
                : BundledSkillEnabledGates.readAutoMemoryEnabledSetting(),
            // [V56 · 用户 2026-08-30 拍板] autoDreamEnabled DB 列主控（V56 列 auto_dream_enabled，
            // 前端可配 + 默认开）；未配置 → null（门控消费点回落默认 true ·
            // AutoDreamConsolidator.isAutoDreamEnabledBySettingsOrEnv）。弃用 settings.json 文件
            // 承载键（旧 BundledSkillEnabledGates.readAutoDreamEnabledSetting 文件三源读取已删）。
            s.getAutoDreamEnabled(),
            // [websearch-ccalign V37] WebSearch 4 列透出（可空；缺省/未配置 → WebSearchTool 读链兜底默认）
            s.getWebsearchEngine(),
            // [保密 · 用户 2026-11-22「明文 apiKey 不能」] 出站只给掩码（****abcd，仅末四位），未配置 → null。
            //   明文只留在 DB 与服务端内部读链（WebSearchTool 直读 SettingsRecord），⛔ 不进任何响应体。
            maskApiKeyForRead(s.getApiKey()),
            // [保密 2026-11-22] 代理口令段只留 user:****@host（主机端口仍可读，便于编辑）；
            //   服务端内部（WebSearch/WebFetch 直读记录）拿的仍是明文。
            com.nexusai.infra.util.ApiKeyHasher.maskProxyPassword(s.getProxy()),
            s.getWebsearchUseSmallModel(),
            // [websearch-resid R-B] WebSearch 第 5 列 websearchBaseUrl 透出（V38；null → WebSearchTool 兜底默认）
            s.getWebsearchBaseUrl(),
            // [websearch-domaincheck V39] 域预检端点透出（V39；null → WebFetchTool 跳过预检）
            s.getWebsearchDomainCheckUrl(),
            // [agent-swarms-setting V42] Agent Swarms 开关透出（V42；null = 未配置不覆盖 CC 原判定链）
            s.getAgentSwarmsEnabled(),
            // [V44] 全局默认权限模式透出（V44 列 permission_mode；null = 未配置 → 回落磁盘 settings.json
            //   defaultMode → default）。存 CC 串原样（round-trip 保真），非枚举 name。
            s.getPermissionMode(),
            // [V45] Yolo 分类器模型透出（V45 列 classifier_model；null = 未配置 → YoloClassifierImpl
            //   兜底主循环模型。yml 覆写 nexusai.classifier.model 在 YoloClassifierImpl 内部仍优先）
            s.getClassifierModel(),
            // [V52 token-compact-fix B1-1] 压缩配置 12 列透出（V52 列；null = 未配置 →
            //   消费点回落 CC 原判定链 env/FeatureFlags/硬编码默认）
            s.getAutoCompactEnabled(),
            s.getReactiveCompactEnabled(),
            s.getContextCollapseEnabled(),
            s.getHistorySnipEnabled(),
            s.getSmSessionMemoryEnabled(),
            s.getSmCompactEnabled(),
            s.getCachedMicrocompactEnabled(),
            s.getTimeBasedMcEnabled(),
            s.getTimeBasedMcGapMinutes(),
            s.getTimeBasedMcKeepRecent(),
            s.getDisableCompact(),
            s.getDisableAutoCompact(),
            // [V54 token-compact-fix B1-1 续] 压缩数值 11 列透出（V54 列；null = 未配置 →
            //   消费点回落 CC 硬编码默认）
            s.getCachedMicrocompactTriggerThreshold(),
            s.getCachedMicrocompactKeepRecent(),
            s.getSmMinTokens(),
            s.getSmMinTextBlockMessages(),
            s.getSmMaxTokens(),
            s.getSmMinimumMessageTokensToInit(),
            s.getSmMinimumTokensBetweenUpdate(),
            s.getSmToolCallsBetweenUpdates(),
            s.getMaxConsecutiveAutocompactFailures(),
            s.getMaxPtlRetries(),
            s.getMaxCompactStreamingRetries(),
            // [V55 fix-transcript-nudge · snip-nudge-percent 2026-09-13] snip nudge 阈值透出
            //   （V55 列 snip_nudge_threshold；语义 = 上下文剩余百分比，值域 1..100）。
            //   null = 未配置 → 消费点回落默认 30%（SnipCompactor.SNIP_NUDGE_DEFAULT_REMAINING_PERCENT）
            s.getSnipNudgeThreshold(),
            // [prompt-align G0-02 V56] 提示词对齐门控 11 列透出（V56 列；null = 未配置 →
            //   消费点回落 CC 原判定链 env/FeatureFlags/硬编码默认/既有判定类）
            //   ⚠️ 已退役的 deferred_tools_delta_enabled（V77 DROP COLUMN）不在透出集内。
            s.getTaskReminderEnabled(),
            s.getSystemPromptBoundaryEnabled(),
            s.getProactiveEnabled(),
            s.getCoordinatorModeEnabled(),
            s.getSkillSearchIntentEnabled(),
            s.getScratchpadEnabled(),
            s.getFrcEnabled(),
            s.getAgentMainThreadEnabled(),
            s.getVerifyPlanReminderEnabled(),
            s.getLanguage(),
            s.getOutputStyle(),
            // [V61] enabledPlugins DB 列透出（V61 列 enabled_plugins，JSON 文本 → Map；
            //   null/解析失败 = 未配置 → InstalledPluginsManager 读链回落 ConfigStorage settings.json
            //   → CC settings（~/.claude/settings.json）双读）
            parseEnabledPlugins(s.getEnabledPlugins()),
            // [V61] pluginClaudeFallback DB 列透出（V61 列 plugin_claude_fallback；
            //   null = 未配置 → 插件双读回落默认 true，原 yml nexusai.feature.plugin-claude-fallback:true）
            s.getPluginClaudeFallback(),
            // [V72 provider-custom-headers D6 · 2026-09-13 补] allowDynamicHeaderValues DB 列透出
            //   （V72 列 allow_dynamic_header_values；null = 未配置 → 默认开）。
            //   不透出这一行，前端开关会**恒显示默认开**（GET 拿不到真实值）——「点了等于没点」的一半。
            s.getAllowDynamicHeaderValues(),
            // [V100 stream-idle-watchdog] streamIdleTimeoutMs DB 列透出（V100 列 stream_idle_timeout_ms；
            //   null/<=0 = 未配置 → StreamIdleWatchdogSettings 回落 env/默认 300000；有效下限 300000）
            s.getStreamIdleTimeoutMs(),
            // [V102] WebFetch 抓取引擎透出（null → WebFetchTool 内置本地抓取）
            s.getWebfetchEngine(),
            // [V103] 市场管理员模式透出（null/false → 前端隐藏「市场管理」）
            s.getMarketAdminEnabled(),
            // [V254 外部渠道] channel 总开关透出（null = 未配置 → 回落 yml nexusai.mcp.channels-enabled）
            s.getChannelsEnabled(),
            // [V258 goal-checkin] 目标 check-in 间隔透出（null = 未配置 → GoalCheckinConfig 默认 30；
            //   不透出这行前端「设置→高级」会恒显示空）
            s.getGoalCheckinMinutes(),
            // [V259 external-agent] 子代理外部运行时透出（不补这两行 ⇒ 前端面板恒显示空/默认）
            s.getSubagentDefaultRuntime(),
            s.getSubagentExternalEnabled(),
            // [V292] 后台向量化并发全局默认透出（不补这行前端恒显示空）
            s.getModelMaxConcurrency(),
            // [V302] 计划审批卡「清空上下文」选项（null = 未配置 → 前端按关闭处理）
            s.getShowClearContextOnPlanAccept(),
            // [V321 peer-settings] 跨会话入站策略原样透出（null = 未显式配置 → 前端显示「自动」，
            //   运行时按权限模式判定；不在此把推导结果写成 accept）
            s.getCrossSessionInbound(),
            // [V333 AFK] AskUserQuestion 超时档位原样透出（null/非法 → 前端按 never 显示，
            //   真正生效时长由 AskUserQuestionAfkTimeoutResolver 在生成本次权限请求时解析）
            s.getAskUserAfkTimeout(),
            // [V334] 权限中继总闸原样透出（null = 未配置；读侧按「默认开」解释）
            s.getChannelsPermissionRelayEnabled(),
            // [V340 模型档位 · 向量/重排] 档位原样透出（null = 未配置 →
            //   KB 检索模型解析退回 kb_config 显式值 → autoPick）
            s.getEmbeddingModelName(),
            s.getRerankModelName()
        );
    }

    // ============== [保密 · 2026-11-22] API key 出站掩码 / 入站哨兵 ==============

    /**
     * 读侧：把库中明文 key 变成出站掩码（{@code ****abcd}，仅保留可辨识末四位）。
     *
     * <p>⛔ 用 {@code maskTail} 而不是 {@code mask}：后者保留前 3 位，{@code sk-} 开头的 key
     * 会把 {@code sk-} 前缀回传出去 —— 验收线是「响应体里不得出现 {@code sk-}」。
     *
     * <p>未配置（null / 空白）→ {@code null}，⛔ 不要用 {@code "****"} 冒充 —— 前端据此区分
     * 「已配置」与「未配置」（{@code maskTail(null)} 也返回 {@code "****"}）。
     *
     * <p>明文的使用者只有服务端内部读链（{@code WebSearchTool} 直读 {@code SettingsRecord}），
     * 不经本 DTO ⇒ 脱敏不影响 WebSearch / WebFetch 的实际调用。
     */
    /**
     * [保密 2026-11-22] 服务端内部读链：WebSearch key 的<b>明文</b>（供 WebFetch DeepSeek 抓取用）。
     *
     * <p>⛔ 不要拿 {@code get().apiKey()} 去发请求：那是给前端的掩码。本方法直读记录，
     * 与 {@code WebSearchTool.readSettings()} 同源（DB 明文），不经脱敏 DTO。
     */
    public String readDbApiKeyPlain() {
        SettingsRecord s = settingsMapper.selectOneById(SINGLETON_ID);
        return s == null ? null : s.getApiKey();
    }

    /**
     * [保密 2026-11-22] 服务端内部读链：WebSearch/WebFetch 代理的<b>真值</b>（含口令）。
     *
     * <p>语义与 {@code WebSearchTool.readProxy} 对齐：null / 空白 → null（直连）。
     * ⛔ 不要用 {@code get().proxy()}（那是 {@code user:****@host} 掩码）。
     */
    public String readDbWebsearchProxy() {
        SettingsRecord s = settingsMapper.selectOneById(SINGLETON_ID);
        if (s == null) return null;
        String v = s.getProxy();
        return v == null || v.isBlank() ? null : v;
    }

    private static String maskApiKeyForRead(String plainKey) {
        if (plainKey == null || plainKey.isBlank()) {
            return null;
        }
        return com.nexusai.infra.util.ApiKeyHasher.maskTail(plainKey);
    }

    /**
     * 写侧：判断入参是不是「回传的掩码」⇒ 视为不修改。
     *
     * <p>两个显式判据（任一命中即掩码）：
     * <ol>
     *   <li>含 {@link com.nexusai.infra.util.ApiKeyHasher#MASK_TOKEN}（掩码必然含，真实 key 不含）；</li>
     *   <li>与「当前库中值的掩码」逐字相等（前端原样回传的精确形态）。</li>
     * </ol>
     *
     * <p>⛔ 不能用长度/字符集推断；空串不算掩码 —— 那是用户点「清空」的显式语义。
     */
    private static boolean isMaskedApiKeyForWrite(String incoming, String storedPlain) {
        // 判据与 provider extraHeaders / MCP env 的 map 哨兵共用同一条（ApiKeyHasher.isMaskedSentinel）。
        return com.nexusai.infra.util.ApiKeyHasher.isMaskedSentinel(incoming, storedPlain);
    }

    // ============== [V61] enabledPlugins JSON 编解码 ==============

    /** [V61] enabled_plugins JSON 文本 → Map<String,Boolean>；null/空白/解析失败 → null（未配置回落）。 */
    private static Map<String, Boolean> parseEnabledPlugins(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            return JSON.readValue(json, new TypeReference<Map<String, Boolean>>() { });
        } catch (Exception e) {
            if (log.isWarnEnabled()) {
                log.warn("[SettingsService] 解析 settings.enabled_plugins 失败，视为未配置: {}", e.getMessage());
            }
            return null;
        }
    }

    /** [V61] Map<String,Boolean> → JSON 文本（null → null 不落库，merge 不覆盖）。 */
    private static String toJson(Map<String, Boolean> map) {
        if (map == null) {
            return null;
        }
        try {
            return JSON.writeValueAsString(map);
        } catch (Exception e) {
            throw new IllegalArgumentException("enabledPlugins 序列化失败: " + e.getMessage(), e);
        }
    }

    /**
     * [V61 · 插件卸载清理链] 从 {@code settings.enabled_plugins} 移除指定插件的启用条目。
     *
     * <p><b>为什么必须清</b>：启动时 {@code InstalledPluginsManager.migrateFromEnabledPlugins}
     * 以 {@code enabled_plugins} 为「已安装」真相源，把仍在表里的插件重新登记成已安装
     * （installPath 指向已删目录）⇒ <b>卸载后重启插件会复活</b>。
     *
     * <p><b>键空间不统一</b>：{@code addInstalledPlugin} 写裸名、{@code migrateFromEnabledPlugins}
     * 写 {@code name@marketplace} ⇒ 本方法按「首个 @ 之前的名字部分」匹配，裸名与 scoped 名一起清。
     *
     * <p><b>幂等</b>：条目本来就不在（未配置 / 已清）⇒ 不写库（避免无谓 UPDATE 与 updated_at 抖动）。
     *
     * @param pluginName 插件名（裸名或 {@code name@marketplace} 皆可）
     */
    public void removeEnabledPlugin(String pluginName) {
        if (pluginName == null || pluginName.isBlank()) {
            return;
        }
        SettingsRecord s = settingsMapper.selectOneById(SINGLETON_ID);
        if (s == null) {
            log.warn("[SettingsService] 清除 enabledPlugins 跳过：settings 单例行不存在");
            return;
        }
        Map<String, Boolean> enabled = parseEnabledPlugins(s.getEnabledPlugins());
        if (enabled == null || enabled.isEmpty()) {
            return;
        }
        String bare = barePluginName(pluginName);
        boolean changed = false;
        for (java.util.Iterator<String> it = enabled.keySet().iterator(); it.hasNext();) {
            String key = it.next();
            if (key == null) {
                continue;
            }
            if (key.equals(pluginName) || bare.equals(barePluginName(key))) {
                it.remove();
                changed = true;
            }
        }
        if (!changed) {
            return;
        }
        s.setEnabledPlugins(toJson(enabled));
        settingsMapper.update(s);
        log.info("[SettingsService] 已清除 enabledPlugins 中的插件条目 plugin={}（剩余 {} 条）",
            pluginName, enabled.size());
    }

    /** 插件标识的「名字部分」（首个 @ 之前）· 裸名与 {@code name@marketplace} 归一。 */
    private static String barePluginName(String pluginId) {
        if (pluginId == null) {
            return "";
        }
        int at = pluginId.indexOf('@');
        return at > 0 ? pluginId.substring(0, at) : pluginId;
    }
}
