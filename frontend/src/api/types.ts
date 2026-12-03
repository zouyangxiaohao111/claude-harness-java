/**
 * 后端 DTO ↔ 前端 TS 类型映射
 * 与 nexusai-backend 的 io.nexusai.dto.* 一一对应
 */

// ---- Provider ----
/**
 * 提供商协议类型（后端 `ProviderType` 枚举的子集）。
 *
 * <p>`openai_response`（OpenAI Responses API · `/v1/responses`）已由后端
 * `ResponsesSdkProvider` 实现，可正常提交并调用。
 */
export type ProviderType = 'openai_compatible' | 'openai_response' | 'anthropic' | 'gemini_code_assist'

/** 协议类型下拉/分段控件的**展示项** · 与 ProviderType 同集合（保留该别名避免大范围改调用方）。 */
export type ProviderProtocolOption = ProviderType

/** 后端响应：ProviderDto（含嵌套 models） */
export interface Provider {
  id: string
  name: string
  type: ProviderType
  baseUrl: string
  apiKeyMasked: string
  extraHeaders: Record<string, string> | null
  enabled: boolean
  models: Model[]
  createdAt?: string
  updatedAt?: string
  /**
   * 鉴权模式（后端 `providers.auth_mode`）：
   * `api_key` = 走下方 API Key；`codex_oauth` = ChatGPT 订阅登录；`claude_oauth` = Claude 订阅登录；
   * `google_oauth` = Google 订阅（Gemini Code Assist）登录
   */
  authMode?: 'api_key' | 'codex_oauth' | 'claude_oauth' | 'google_oauth'
  /**
   * 订阅账号标识（后端 `providers.oauth_account_id`）。
   * 仅 `codex_oauth` 有值 —— Claude 的 token 响应不带账号标识，恒为 null。
   */
  oauthAccountId?: string | null
  /** 订阅 token 过期时间（后端 `providers.oauth_expires_at`）；仅供展示/判断，前端不自行刷新 */
  oauthExpiresAt?: number | null
  /**
   * [V299] 归属品牌 key（`BuiltinProviderCatalog.BRANDS[].key`）。
   * 一个品牌可以有多条连接（不同 Key / 不同账号）；null = 自定义连接。
   */
  brandKey?: string | null
}

/** POST 请求：完整 key 由后端脱敏 */
export interface CreateProviderRequest {
  name: string
  type?: ProviderType
  baseUrl: string
  apiKey: string
  extraHeaders?: Record<string, string>
  enabled?: boolean
  /** [V299] 归属品牌；不传时后端按 host/name 自动识别一次 */
  brandKey?: string
}

/** PATCH 请求：所有字段可选 */
export interface UpdateProviderRequest {
  name?: string
  type?: ProviderType
  baseUrl?: string
  apiKey?: string
  extraHeaders?: Record<string, string> | null
  enabled?: boolean
  /** [V299] null/缺省 = 不改；空串 = 移出品牌（改回自定义） */
  brandKey?: string | null
}

// ---- Model ----
/** Model tag · [D5] 自由文本（1-8 位大写字母/数字）· 历史 5 值保留品牌色，其余哈希配色。 */
export type ModelTag = string
export type ModelType =
  | 'chat' | 'text' | 'vision' | 'multimodal'
  | 'image_generation' | 'embedding' | 'audio' | 'rerank' | 'moderation'
  | 'tts' | 'asr'  // 0.4.0 契约：语音合成/识别（保留 audio 兼容）

export interface Model {
  id: string
  name: string
  alias: string | null
  tag: ModelTag
  desc: string
  type: ModelType
  maxTokens: number
  temperature: number | null
  topP: number | null
  think: string | null
  /**
   * 模型级「额外请求体」（JSON 对象字符串 · models.extra_body，V104）。
   * 后端构造请求时逐键合并进 body（只增/覆盖同名键，不替换整包）；空 = 无额外参数。
   * 与 think 互不影响。
   */
  extraBody?: string | null
  enabled: boolean
  /** 模型级上下文窗口（models.max_context_tokens 列 · 影响压缩阈值计算） */
  maxContextTokens: number | null
  /** 向量维度（仅 type=embedding 生效 · models.embedding_dimensions，V200）；null = 服务端默认 */
  embeddingDimensions?: number | null
  /** 单次 embedding 请求文本条数上限（仅 type=embedding 生效 · models.embedding_batch_size）；null/≤0 = 10 */
  embeddingBatchSize?: number | null
  /**
   * 后台并发上限（仅后台向量化生效 · models.max_concurrency，V291）。
   * 限制文档入库/图片向量化对同一模型的并发调用数，按模型 ID 共享；null/0 = 全局默认 32，负数 = 不限。
   * 交互式问答的查询编码不受影响。
   */
  maxConcurrency?: number | null
  /** 重排默认返回条数（仅 type=rerank 生效 · models.rerank_top_n）；null = 服务端默认 */
  rerankTopN?: number | null
  /** 重排默认指令（仅 type=rerank 生效 · models.rerank_instruct）；null/空 = 不发送 */
  rerankInstruct?: string | null
  /**
   * 所属提供商 ID · `models.provider_id`。
   *
   * <p>⭐ 2026-11-11 用户裁定：模型选择项显示成 `provider/modelName`，
   * 否则同名模型（实测 `deepseek-v4.1-flash` 有三个 provider 各一份）在下拉里分不清。
   */
  providerId?: string | null
  /** 所属提供商显示名 · `providers.name`（provider 已删 ⇒ null，显示时回退 providerId） */
  providerName?: string | null
}

export interface CreateModelRequest {
  name: string
  alias?: string | null
  tag: ModelTag
  desc?: string
  type: ModelType
  maxTokens?: number
  /** 模型级上下文窗口（models.max_context_tokens 列 · 影响压缩阈值计算） */
  maxContextTokens?: number | null
  temperature?: number | null
  topP?: number | null
  think?: string | null
  /** 模型级额外请求体（JSON 对象字符串 · models.extra_body）· 逐键合并进请求体 */
  extraBody?: string | null
  /** 向量维度（仅 type=embedding 生效）；null = 服务端默认 */
  embeddingDimensions?: number | null
  /** 单次 embedding 请求文本条数上限（仅 type=embedding 生效）；null/≤0 = 10 */
  embeddingBatchSize?: number | null
  /** 后台并发上限（仅后台向量化生效）；null/0 = 全局默认 32 */
  maxConcurrency?: number | null
  /** 重排默认返回条数（仅 type=rerank 生效）；null = 服务端默认 */
  rerankTopN?: number | null
  /** 重排默认指令（仅 type=rerank 生效）；null/空 = 不发送 */
  rerankInstruct?: string | null
  enabled?: boolean
}

export interface UpdateModelRequest {
  name?: string
  alias?: string | null
  desc?: string
  type?: ModelType
  maxTokens?: number
  /** 模型级上下文窗口（models.max_context_tokens 列 · PATCH 语义：null 不更新，传 null 显式清空） */
  maxContextTokens?: number | null
  temperature?: number | null
  topP?: number | null
  think?: string | null
  /** 模型级额外请求体（JSON 对象字符串 · PATCH 语义：null 不更新，空串显式清空） */
  extraBody?: string | null
  /** 向量维度（仅 type=embedding 生效）· PATCH 语义：null 不更新 */
  embeddingDimensions?: number | null
  /** 单次 embedding 请求文本条数上限（仅 type=embedding 生效）· PATCH 语义：null 不更新 */
  embeddingBatchSize?: number | null
  /** 后台并发上限（仅后台向量化生效）· PATCH 语义：null 不更新 */
  maxConcurrency?: number | null
  /** 重排默认返回条数（仅 type=rerank 生效）· PATCH 语义：null 不更新 */
  rerankTopN?: number | null
  /** 重排默认指令（仅 type=rerank 生效）· PATCH 语义：null 不更新，空串显式清空 */
  rerankInstruct?: string | null
  enabled?: boolean
  // tag 锁定：不在此
}

// ---- Test connection ----
export interface TestConnectionResponse {
  ok: boolean
  latencyMs: number | null
  message: string
  details: Record<string, unknown> | null
  /** MCP 测试连接的真实 tools/list 工具名（非 MCP/失败时为空数组）；Provider/DB 测试不返回该字段 */
  tools?: string[] | null
}

/**
 * 远端提供商的**一个模型**（后端已把各家键名归一化）。
 *
 * <p>⚠️ `contextWindow` / `maxOutputTokens` 为 null = **提供商没给**（标准 OpenAI 形态就是如此）
 * ⇒ 前端落默认值并在界面上标出「默认值」，⛔ 不能把 null 当 0（0 会让压缩阈值失效）。
 */
export interface RemoteModel {
  id: string
  name: string | null
  contextWindow: number | null
  maxOutputTokens: number | null
}

/** 拉取远端模型清单的结果（失败不抛异常 ⇒ ok=false + 中文原因，前端保留手动添加入口）。 */
export interface RemoteModelsResponse {
  ok: boolean
  models: RemoteModel[]
  message: string
}

// ---- OAuth（ChatGPT 订阅登录）----
/** `POST /providers/{id}/oauth/authorize`：返回要在浏览器打开的授权地址 */
export interface OAuthAuthorizeResponse {
  url: string
}

/** `POST /providers/{id}/oauth/complete`：ok=false 时带中文原因（HTTP 400） */
export interface OAuthCompleteResponse {
  ok: boolean
  message?: string
}

// ---- OAuth（Google 订阅 · Gemini Code Assist）----
/** `POST /providers/{id}/oauth/google/authorize`：授权地址 + 在途授权过期时刻（epoch ms） */
export interface GoogleOAuthAuthorizeResponse {
  url: string
  expiresAt: number
}

/**
 * `GET /providers/{id}/oauth/google/status`（纯只读，无刷新/认证副作用）。
 *
 * <p>`expiresAt`：pending = 在途授权 TTL；ready = token 实际过期时刻。
 * project 不在 ProviderDto 上，资格诊断以本接口的 `oauthProject` 为准。
 */
export interface GoogleOAuthStatus {
  status: 'logged_out' | 'pending' | 'onboarding' | 'ready' | 'error'
  oauthProject: string | null
  expiresAt: number | null
  message: string | null
}

// ---- Skill ----
export interface Skill {
  id: string
  name: string
  description: string
  enabled: boolean
  builtin: boolean
  config: Record<string, unknown> | null
}
export interface CreateSkillRequest {
  name: string
  description?: string
  enabled?: boolean
  config?: Record<string, unknown>
}
export interface UpdateSkillRequest extends Partial<CreateSkillRequest> {}

// ---- Skill Improvement（FNT-DC-01/FE-10）----
/** 改进项（对齐后端 SkillImprovementHook.SkillUpdate：section/change/reason） */
export interface SkillUpdate {
  section: string
  change: string
  reason: string
}
/** GET /api/v1/skill-improvement/suggestion 响应（对齐后端 PendingSuggestion） */
export interface SkillImprovementSuggestion {
  skillName: string
  updates: SkillUpdate[]
}
/** POST /api/v1/skill-improvement/decision 响应 */
export interface SkillImprovementDecisionResponse {
  status: string
  skillName: string
}

// ---- 子代理（FNT-SUB-01/07）----
/**
 * 子代理颜色 key → 主题色（本地映射）。
 * 后端 SubagentTool.AGENT_COLOR_TO_THEME_COLOR（red → red_FOR_SUBAGENTS_ONLY 等）无出站端点，
 * 前端无法拿到运行时的 agent→color 关联，故本地定义常用色 key → 主题色渲染（不穷举）。
 */
export const SUBAGENT_THEME_COLORS: Record<string, string> = {
  red: 'var(--error)',
  orange: '#D08954',
  yellow: 'var(--warning)',
  green: 'var(--success)',
  cyan: 'var(--running)',
  blue: '#5B8DC9',
  purple: '#8B6FB5',
  pink: '#D47A9E',
}

/** 子代理颜色兜底调色板（未命中显式色 key 时按名稳定取色） */
const SUBAGENT_PALETTE = [
  'var(--accent)', '#5B8DC9', 'var(--success)', 'var(--warning)',
  '#8B6FB5', '#D47A9E', '#D08954', 'var(--error)',
]

/**
 * 子代理名 → 颜色点（前端本地稳定配色）。
 * 显式色 key（AGENT_COLORS 8 色）命中直接返回；否则按名字 hash 取调色板，保证同名同色。
 */
export function subagentColor(author: string | null | undefined): string {
  if (!author) return 'var(--accent)'
  const key = author.toLowerCase()
  const explicit = SUBAGENT_THEME_COLORS[key]
  if (explicit) return explicit
  let h = 0
  for (let i = 0; i < author.length; i++) h = (h * 31 + author.charCodeAt(i)) >>> 0
  return SUBAGENT_PALETTE[h % SUBAGENT_PALETTE.length]
}

// ---- McpServer ----
export type McpStatus = 'running' | 'stopped' | 'error' | 'pending'
export interface McpServer {
  id: string
  name: string
  /** 展示名（后端 McpServerDto.userFacingName · 列表优先展示） */
  userFacingName?: string | null
  command: string
  args: string[] | null
  env: Record<string, string> | null
  status: McpStatus
  lastError: string | null
  enabled: boolean
  createdAt?: string
  /** 审批态（后端 McpServerDto.approvalStatus）：'approved'|'rejected'|'pending'；pending 时 status 仍为运行时态 */
  approvalStatus?: 'approved' | 'rejected' | 'pending' | null
  /** 传输类型（后端 McpServerDto.type：'stdio'|'sse'|'http'...，缺省 stdio） */
  type?: string
  /** 远程反解 URL（type≠stdio 时，后端取自 command 列） */
  url?: string | null
  /** 远程请求头（sse/http） */
  headers?: Record<string, string> | null
  /** 远程 OAuth 配置（sse/http） */
  oauth?: Record<string, unknown> | null
  /** 写目标 scope（list 不回传，仅 create/update 响应） */
  scope?: string | null
  filePath?: string | null
  warnings?: string[] | null
  /** [V295] 启动自启（本仓对 CC 的扩展层）：应用启动时自动连接。enabled=false 时恒 false。 */
  autoStart?: boolean
  /** [V295] 运行时状态（不落库 · 后端现算，优先于 status 用于徽标） */
  runtimeStatus?: McpRuntimeStatus
}

/** MCP 运行时状态（对齐后端 McpRuntimeStatus；CC 五态 + 本仓 stopped + reauth_required） */
export type McpRuntimeStatus =
  | 'connected'
  | 'pending'
  | 'failed'
  | 'needsAuth'
  | 'reauth_required'
  | 'disabled'
  | 'stopped'
export interface CreateMcpRequest {
  name: string
  /** stdio 传输时必填启动命令；sse/http 远程 server 用 url（后端条件校验，command 去 @NotBlank） */
  command?: string
  args?: string[]
  env?: Record<string, string>
  enabled?: boolean
  /** 传输类型 stdio|sse|http，缺省 stdio（后端 McpCreateRequest.type） */
  type?: string
  /** 远程（sse/http）地址 */
  url?: string
  /** 远程请求头（sse/http） */
  headers?: Record<string, string>
  /** 远程 OAuth 配置（sse/http） */
  oauth?: McpOAuthRequest
  /** OAuth client secret · 仅当 oauth.clientId 同时存在才生效（落 keychain 等价物，不进 config） */
  clientSecret?: string
  /** 写目标 scope（local|user|project|...，REST 缺省 project） */
  scope?: string
  /** [V295] 启动自启 · 缺省 = enabled（对齐 CC「启用即启动即连」） */
  autoStart?: boolean
}
/** 远程 OAuth 配置（对齐后端 McpOAuthRequest） */
export interface McpOAuthRequest {
  clientId?: string
  /** 字符串；非数字/0 静默丢弃 */
  callbackPort?: string
  authServerMetadataUrl?: string
  xaa?: boolean
  /** 期望 scope（空格分隔；后端 buildAuthorizationUrl 直接使用） */
  scopes?: string
  /** 显式授权端点（可选：覆盖自动发现） */
  authorizationEndpoint?: string
  /** 显式令牌端点（可选：覆盖自动发现） */
  tokenEndpoint?: string
}
export interface UpdateMcpRequest extends Partial<CreateMcpRequest> {}

/** .mcp.json 导入结果（对齐后端 McpServerService.McpServerImportResult：imported/blocked/suppressed）。
 *  pending server 不在此结果中——导入即落库（approvalStatus='pending'），前端经 McpServer 列表可见。 */
export interface McpImportResult {
  imported: number
  blocked: string[]
  suppressed: string[]
}

// ---- DatabaseConnection ----
export type DatabaseType = 'postgres' | 'mysql' | 'sqlite' | 'mongodb'
export interface DatabaseConnection {
  id: string
  name: string
  type: DatabaseType
  host: string
  port: number
  database: string
  user: string
  passwordMasked: string  // always '****'
  status: string
  lastError: string | null
}
export interface CreateDatabaseRequest {
  name: string
  type: DatabaseType
  host: string
  port: number
  database: string
  user?: string
  password: string
}
export interface UpdateDatabaseRequest extends Partial<Omit<CreateDatabaseRequest, 'password'>> {
  password?: string
}

// ---- Schedule ----
export type ScheduleKind = 'cron' | 'once' | 'interval'
/**
 * 任务生命周期（后端 ScheduleScope 枚举）。
 * - `SESSION`（**默认** · 对齐 CC `CronCreateTool.ts:117` `durable = false`）：**仅存活于该会话**
 *   —— 会话结束自动清理（后端 `cleanupBySession`）；`sessionId` 表示**生命周期绑定**；
 *   会话已关则**不再消费**。
 * - `DURABLE`：落盘持久，跨进程/重启保留；`sessionId` 表示**归属对话/注入目标**
 *   （fire 时 transcript 归创建会话；创建会话已关则 headless 代跑）。
 * ⚠️ 两者**都带 sessionId**（后端无条件落库），生命周期判定以 scope 列为权威。
 * ⚠️ 缺省值只管**新建**；存量行读侧以落库的 scope 列为权威，不因缺省值改动而变化。
 */
export type ScheduleScope = 'DURABLE' | 'SESSION'

/**
 * 会话形态（A/B/C/D）· 缺省 `REUSE`（对齐后端 `SessionMode.parseOrDflt`）。
 *
 * <p>与 {@link ScheduleScope} **正交**：scope 讲「生命周期」，本枚举讲「执行时用哪个会话」。
 * ⚠️ 不挂在 scope 上 —— 后端 `lookupScope` 遇未知值静默回落 DURABLE，`sweepSessionTasksAtStartup`
 * 会删 SESSION 值的新形态任务。
 *
 * - `REUSE`（A）绑定已有会话：写进该会话，能读到它全部历史；会话被删 ⇒ 降级为 `NEW_EACH`
 * - `NEW_EACH`（B）每次触发都新建：全新上下文，零历史，30 天后清理
 * - `NEW_ONCE`（C）新建后绑定住：专属会话，长期累积，**任务删了才删**
 * - `NONE`（D）不绑定会话：后台静默执行，不产生任何会话，仅留运行记录
 */
export type SessionMode = 'REUSE' | 'NEW_EACH' | 'NEW_ONCE' | 'NONE'

export interface Schedule {
  id: string
  name: string
  kind: ScheduleKind
  cron: string | null
  intervalSeconds: number | null
  runAt: string | null
  command: string
  description: string
  lastRunAt: string | null
  lastRunStatus: string | null
  /**
   * 生命周期（后端 `ScheduleDto.scope`）。两 scope 都带 sessionId，⛔ 不要用它反推 scope。
   * 缺省（旧行 scope 列为 NULL）时按 `DURABLE` 处理（对齐后端 lookupScope 兜底）。
   */
  scope?: ScheduleScope | null
  /** 归属/绑定的会话（见 {@link ScheduleScope}：DURABLE=归属对话，SESSION=生命周期绑定） */
  sessionId?: string | null
  /** 创建者 teammate agentId（主线程恒 null） */
  agentId?: string | null
  /** 任务的项目锚 · 仅 DURABLE 非 null（由后端按 sessionId 解析并覆盖请求体，客户端不可伪造）；SESSION 恒 null */
  boundProject?: string | null
  /**
   * 会话形态（A/B/C/D）· 缺省 `REUSE`（对齐后端 `SessionMode.parseOrDflt`：脏值回落 REUSE）。
   * ⛔ 存量行（V306 之前创建的）恒为 REUSE ⇒ 列表上的归属胶囊按 A 显示。
   */
  sessionMode?: SessionMode | null
  /** 通知目标 = **聊天 id**（`im_chat.id`）· 空 = 不通知（结果只在运行记录里看） */
  notifyChats?: string[] | null
  /** 冗余渠道 id（列表展示省一次 join）· 后端不依赖它做逻辑 */
  notifyChannelIds?: string[] | null
  /**
   * V317 · 任务指定的「专家」（主线程 agent）· null/空 = 不指定。
   *
   * <p>⛔ 不是 `agentId`（那是 teammate 队友）。落点是**新建会话时**写进
   * `sessions.main_thread_agent`（`LlmAgentLoop.buildEffectivePromptOptions` 据此替换系统提示词）。
   *
   * <p>⚠️ 只有 `NEW_EACH` / `NEW_ONCE` 形态能有值；`REUSE` / `NONE` 传非空会被后端 400 拒绝。
   */
  mainThreadAgent?: string | null
}

/** 运行记录状态 · `running` = 还在跑（或崩在收口前，供排查） */
export type ScheduleRunStatus = 'running' | 'ok' | 'error' | 'cancelled'

/**
 * 定时任务的一次执行记录（V306 `schedule_runs` 表 · GET /api/v1/schedules/{id}/runs）。
 *
 * <p>与 `schedules.last_run_status` 不同：后者在**入队那一刻**就写了（假信号），
 * 本表记录的是 run **真正结束**后的结果。
 */
export interface ScheduleRun {
  id: string
  scheduleId: string
  /** 冗余存任务名 —— 任务删了也能看懂这条记录是什么 */
  scheduleName: string
  /** 本轮**实际**用的形态（降级后的值，不是创建时配置） */
  sessionMode?: SessionMode | null
  /** 触发来源：`quartz`（定时）| `manual`（REST runNow） */
  triggerSource?: string | null
  status: ScheduleRunStatus | string
  startedAt: string | null
  finishedAt: string | null
  durationMs: number | null
  /** 本轮实际用的会话 id · `NONE` 形态为空 */
  sessionId: string | null
  /** 本轮执行的 prompt */
  prompt: string | null
  /** 结果摘要（`AgentState.lastAssistant()` 截断） */
  outputSummary: string | null
  /** 失败原因 */
  error: string | null
  /** 每个通知目标的投递结果 · JSON 数组字符串（`[{chatId,chatName,platform,ok,error}]`）· null = 没配通知目标 */
  notifyResultJson: string | null
  createdAt?: string | null
}
export interface CreateScheduleRequest {
  name: string
  kind: ScheduleKind
  cron?: string
  intervalSeconds?: number
  runAt?: string
  command?: string              // hidden from UI but accepted in API
  description?: string
  /**
   * 任务所属会话（[cwd3]）。**两个 scope 都必填**（REST 路径）：
   * - `DURABLE`：后端从它解析任务的项目锚（boundProject），并**忽略**请求体里的 boundProject
   *   （防客户端伪造锚）。缺 id / 传 "no-session" 哨兵 / 解析不到绑定项目根 ⇒ 400。
   * - `SESSION`：仅要求非空（后端 service 层校验），语义是**生命周期绑定**。
   * ⇒ 无活动会话时**两种任务都建不了**（前端置灰按钮并说明，见 SchedulesPanel）。
   */
  sessionId?: string
  /**
   * 生命周期：`SESSION`（默认 · 对齐 CC）| `DURABLE`。缺省由后端两处三元决定
   * （`ScheduleController.create` / `ScheduleService.create`，同为 SESSION），UI 选择器初值同。
   * ⚠️ [cwd3 D6] **创建后不可变** —— update 请求带 scope/sessionId 会被后端 400 拒绝。
   */
  scope?: ScheduleScope
  /**
   * 会话形态（A/B/C/D）· 缺省 REUSE。
   *
   * <p>⚠️ **B/C/D 形态不需要 sessionId**（后端 `ScheduleService.create` 只对 REUSE 形态要求会话）
   * ⇒ 无活动会话时也能建任务（设计稿 ⑩「不再置灰添加按钮」）。
   */
  sessionMode?: SessionMode
  /** 通知目标聊天 id（`im_chat.id`）· 空 = 不通知 */
  notifyChats?: string[]
  /** 冗余渠道 id · 可空 */
  notifyChannelIds?: string[]
  /**
   * V317 · 任务指定的「专家」（主线程 agent）· 可空 = 不指定。
   *
   * <p>⚠️ 只有 `NEW_EACH` / `NEW_ONCE` 能带非空值；`REUSE` / `NONE` 带非空 ⇒ 后端 400
   * 「只有『每次触发都新建』/『新建后绑定住』的任务才能指定专家」。
   */
  mainThreadAgent?: string
}
export interface UpdateScheduleRequest extends Partial<CreateScheduleRequest> {}

export interface RunNowResponse {
  executed: boolean
  output: string
}

/** 权限模式（对齐 CC permissions.defaultMode · 6 种全量；计划模式 plan 并入权限模块，工具旁不再独立展示） */
export type PermissionMode = 'default' | 'plan' | 'acceptEdits' | 'bypassPermissions' | 'dontAsk' | 'auto'
/**
 * 权限模式中文标签（环境配置 + Composer 选择器用）。
 *
 * <p>⛔ `dontAsk` 的短标签必须能自证「不是自动放行」：Composer 的 `pm-value` 芯片**只显示标签**
 * （抽屉里才有说明小字），写成「不询问」会被读成「不问就放行」—— 与真实语义相反。
 */
export const PERMISSION_MODE_LABELS: Record<PermissionMode, string> = {
  default: '默认',
  plan: '计划模式',
  acceptEdits: '接受编辑',
  bypassPermissions: '绕过权限',
  dontAsk: '不询问（拒绝）',
  auto: '自动',
}
/**
 * 权限模式说明（抽屉选项旁小字 · 超宽省略 + hover title 显示完整）。
 *
 * <p>6 条逐条对照 CC 语义定义（{@code claude-code-best/src/entrypoints/sdk/coreSchemas.ts:347-355}
 * 的 6 句 describe），中文说清功能、不直译：
 * <ul>
 *   <li>{@code default} = "Standard behavior, prompts for dangerous operations."</li>
 *   <li>{@code acceptEdits} = "Auto-accept file edit operations."</li>
 *   <li>{@code bypassPermissions} = "Bypass all permission checks."</li>
 *   <li>{@code plan} = "Planning mode, no actual tool execution."</li>
 *   <li>{@code dontAsk} = <b>"Don't prompt for permissions, deny if not pre-approved."</b>
 *       —— ⚠️ 语义是<b>不弹窗 + 未预先批准的一律拒绝</b>（严格模式），
 *       <b>不是</b>「不询问就自动批准」（那是 {@code bypassPermissions}）。
 *       后端实现一致：{@code ToolPermissionGate.applyDontAskTransform}（Ask → Deny，
 *       文案 "Permission to use X has been denied because NexusAI is running in don't ask mode."）。</li>
 *   <li>{@code auto} = "Automatic mode (transcript classifier)."</li>
 * </ul>
 */
export const PERMISSION_MODE_DESCRIPTIONS: Record<PermissionMode, string> = {
  default: '每个敏感操作询问',
  plan: '只读探索，不执行修改',
  acceptEdits: '自动接受文件编辑',
  bypassPermissions: '绕过所有权限',
  dontAsk: '不弹窗；未预先批准的会被拒绝',
  auto: '自动判定（classifier）',
}

// ---- AppSettings（对齐后端 SettingsDto · GET/PUT /api/v1/settings）----
/**
 * [peer-message] 跨会话入站策略（后端 settings.cross_session_inbound 列，V321）。
 *
 * <ul>
 *   <li>`auto` —— 按 mode-parity 自动判定（CC 默认；GET 返回该值表示列 NULL）；</li>
 *   <li>`accept` —— 一律接收；</li>
 *   <li>`hold` —— 挂起待用户批准（未批准不进入模型历史）；</li>
 *   <li>`refuse` —— 一律拒绝。</li>
 * </ul>
 *
 * ⚠️ 三态契约（方案 §7.1 P-C01/P-C02）：GET 的 null/`auto` 都显示为「自动」；PUT `auto` = 清列
 * （落 NULL）；PUT **省略字段** = 保持现值。本类型只定义值域，写入语义归 E 批设置页/后端。
 */
export type CrossSessionInbound = 'auto' | 'accept' | 'hold' | 'refuse'

/** 后端 SettingsDto · 用户全局设置（singleton，未配置字段为 null） */
/**
 * [V333 AFK] AskUserQuestion 超时档位 · 对齐 CC settings.askUserQuestionTimeout 的值域。
 *
 * <p>`never`（默认，等价用户说的"关"）= 卡片持久显示、不自动继续；`60s`/`5m`/`10m` =
 * 卡片倒计时，到点只提交已作答项（未答不填默认值）。
 */
export type AskUserAfkTimeoutSetting = 'never' | '60s' | '5m' | '10m'

export interface AppSettings {
  theme: 'light' | 'dark' | 'auto' | null        // 后端 Theme 枚举
  fontSize: 'small' | 'medium' | 'large' | null  // 后端 FontSize 枚举
  accent: string | null
  animationsEnabled: boolean | null
  /** 界面/AI 回复语言（后端 settings.language 列 · 存语言显示名如「中文」或特殊值 auto=按本机时区自动解析） */
  language?: string | null
  // 0.4.0 契约：settings 存模型全名 providerName/modelName（V28 RENAME *_model_id → *_model_name）
  mainModelName: string | null
  fastModelName: string | null
  // provider-env 档位模型（后端 settings 表 weak/medium/strong/subagent_model_name 列）
  weakModelName: string | null
  mediumModelName: string | null
  strongModelName: string | null
  subagentModelName: string | null
  /** 压缩窗口上限（auto_compact_window 列）：留空=不限制；设置后 min(模型窗口, 值) 只缩不扩 */
  autoCompactWindow: number | null
  /** 流空闲超时（毫秒；stream_idle_timeout_ms 列 V78）：超过该时长没有任何输出时自动中断；
   *  留空=默认 300000（5 分钟）；有效下限 300000（低于下限会被抬到 300s）。「通用」页可配。 */
  streamIdleTimeoutMs?: number | null
  /** [V302] 计划审批卡是否显示「批准并清空上下文执行」（show_clear_context_on_plan_accept 列）·
   *  null/未设置 = 关闭（只显示保留上下文）。「通用」页可配。 */
  showClearContextOnPlanAccept?: boolean | null
  // 2026-11-12 删除 maxOutputTokens：V285 DROP 列；输出上限唯一入口 =
  // 模型配置页「生成参数 · max tokens」（models.max_tokens）
  /** 回落模型全名（V28 RENAME fallback_model_name） */
  fallbackModelName: string | null
  // 0.4.0 新增档位（使用先不使用 · 后端 settings 列 multimodal/tts/asr_model_name）
  multimodalModelName: string | null
  ttsModelName: string | null
  asrModelName: string | null
  /** [V340 模型档位] 向量模型档位（settings.embedding_model_name · 仅接受 type=embedding 的模型；
   *  null/undefined=未配置 → KB 检索模型解析退回 kb_config → autoPick）。一键配置 ⛔ 不覆盖本档。 */
  embeddingModelName?: string | null
  /** [V340 模型档位] 重排模型档位（settings.rerank_model_name · 仅接受 type=rerank 的模型）。
   *  一键配置 ⛔ 不覆盖本档。 */
  rerankModelName?: string | null
  /** 自动记忆开关（settings.json 承载 · 后端提供读写 API） */
  autoMemoryEnabled: boolean | null
  /** 自动记忆目录路径（对齐 CC getAutoMemPathSetting · 留空用默认 ~/.claude/projects/.../memory） */
  autoMemoryDirectory: string | null
  /** 全局默认权限模式（环境配置可改 · 会话未覆盖时回落此值） */
  permissionMode?: PermissionMode | null
  // 0.4.4 契约：WebSearch 工具配置（对齐后端 SettingsDto 字段名）
  /** WebSearch 搜索引擎（默认 anysearch） */
  websearchEngine?: string | null
  /**
   * WebSearch API key（空 → 内置默认兜底）。
   *
   * <p>⚠️ 读接口（GET/PUT /settings）只回**掩码**（如 `****abcd`，仅末四位），明文永不出后端。
   * 非空即「已配置」；提交时传掩码会被后端当作「未修改」（掩码哨兵），清空须显式传空串。
   */
  apiKey?: string | null
  /** WebSearch 代理（空 → 直连） */
  proxy?: string | null
  /** WebSearch 小模型开关（弱模型负责结果总结） */
  websearchUseSmallModel?: boolean | null
  /** WebSearch 引擎 Base URL（默认 https://api.anysearch.com） */
  websearchBaseUrl?: string | null
  /** WebSearch 域预检端点（空 → 跳过预检） */
  websearchDomainCheckUrl?: string | null
  /** WebFetch 抓取引擎（builtin=内置本地抓取 / deepseek=DeepSeek /v1/tools/fetch；空=builtin） */
  webfetchEngine?: string | null
  /** 市场管理员模式（默认关）· true 才在设置页显示「市场管理」；上架能力不受影响 */
  marketAdminEnabled?: boolean | null
  /** 外部渠道（channel）能力门（settings.channels_enabled · V334 起默认开）· true 才允许 MCP channel
   *  server 注册入站通知 handler（后端 ChannelNotificationGate 门序[2] 实时读）。
   *  null/undefined = 未配置 → 默认开（DB 唯一权威；yml nexusai.mcp.channels-enabled 不再参与判定）。 */
  channelsEnabled?: boolean | null
  /** [V258] 目标 check-in 间隔（分钟）· 对齐 CC `CLAUDE_CODE_GOAL_CHECKIN_MINUTES`（默认 30）。
   *  /goal 目标因后台任务未归位而延迟评估时，每 N 分钟注入一次 check-in 提示（指数退避 ×2、最多 3 次）。
   *  null/undefined = 未配置 → 后端默认 30；0 = 显式关闭。 */
  goalCheckinMinutes?: number | null
  /** [V259 external-agent] 子代理默认外部运行时 id（claude / codex / opencode / pi）。
   *  空/null = 全用内置子代理（默认）；配了则「未显式指定 subagent_type」时派给它。
   *  ⚠️ 用户显式传 subagent_type 时永远优先，本值不生效。
   *  ⚠️ 值域是 **runtime id**，不是 agentType（codex-external 那种）——
   *  后端写侧只认 runtime id，派发侧也按 runtime id 反查 agentType。 */
  subagentDefaultRuntime?: string | null
  /**
   * 后台向量化并发上限的全局默认（settings.model_max_concurrency，V292）。
   *
   * <p>对齐源站系统设置 `model.max_concurrency`：模型未单独配置
   * `models.max_concurrency` 时用本值；null/0 = 后端常量 32。
   * 只影响后台入库/图片向量化，不影响交互式问答。
   */
  modelMaxConcurrency?: number | null
  /** [V259 external-agent] 外部运行时总开关。null/undefined = 未配置（yml 兜底）；
   *  false = 用户显式关闭（压过 yml 的 true，避免「关了重启又活」）。 */
  subagentExternalEnabled?: boolean | null
  /** Agent Swarms 功能开关（设置页「环境配置」模块写 · 后端 TaskSystemConfig.isAgentSwarmsEnabled 读） */
  agentSwarmsEnabled?: boolean | null
  /**
   * [peer-message] 跨会话入站策略（V321 cross_session_inbound 列 · 设置页「权限与协作」段）。
   *
   * <p>三态语义：`null`/`undefined` = 未配置（GET 显示「自动」，后端 NULL 等价 auto）；
   * PUT 省略字段 = 保持现值；PUT `'auto'` = 显式清除为 NULL。仅 D 批写 `types.ts`，E 批补 UI/后端。
   */
  crossSessionInbound?: CrossSessionInbound | null
  /**
   * [V333 AFK] AskUserQuestion 超时档位（V333 ask_user_afk_timeout 列 · 设置页「权限与协作」段）。
   * `never`/null = 不自动继续（默认）；`60s`/`5m`/`10m` = 卡片倒计时，到点以「只提交已答」放行。
   */
  askUserAfkTimeout?: AskUserAfkTimeoutSetting | null
  /**
   * [V334] 权限中继门（settings.channels_permission_relay_enabled）。默认开。
   * 两个门都开 ≠ 会推送；推送 = 两门开 + 本会话已绑定渠道 + 工具不要求用户交互（Ask 不走中继）。
   */
  channelsPermissionRelayEnabled?: boolean | null
  /** 协调者模式开关（设置页「环境配置」模块写 · 后端 PromptAlignSettingsResolver.coordinatorModeEnabled 读；未配置/null → 关闭） */
  coordinatorModeEnabled?: boolean | null
  /** 权限分类器模型全名（V45 列 classifier_model；留空 → 主循环模型，对齐 CC getClassifierModel 兜底 getMainLoopModel） */
  classifierModel?: string | null
  // 0.5.x 契约：五层压缩开关（对齐后端 SettingsDto 新增 12 字段 camelCase · settings 表列承载）
  /** 主动压缩总开关（对齐 CC globalConfig.autoCompactEnabled） */
  autoCompactEnabled?: boolean | null
  /** 反应式压缩开关（对齐 CC reactiveCompactEnabled · 异步/被压制请求触发即时压缩） */
  reactiveCompactEnabled?: boolean | null
  /** 上下文折叠开关（对齐 CC contextCollapseEnabled · 管理性提示折叠入上下文） */
  contextCollapseEnabled?: boolean | null
  /** 历史裁剪开关（对齐 CC historySnipEnabled · 长对话 Snip 历史窗口） */
  historySnipEnabled?: boolean | null
  /** snip 提示「上下文剩余百分比」阈值（有效域 1..100），null = 用后端默认 30。判据口径 = ContextUsageCalculator.snapshot（窗口取 DB models.max_context_tokens，已用取真实 API usage） */
  snipNudgeThreshold?: number | null
  /** 会话记忆开关（对齐 CC smSessionMemoryEnabled · Session Memory 服务） */
  smSessionMemoryEnabled?: boolean | null
  /** 会话记忆压缩开关（对齐 CC smCompactEnabled） */
  smCompactEnabled?: boolean | null
  /** 缓存微压缩开关（对齐 CC cachedMicrocompactEnabled · cache_edits 微压缩） */
  cachedMicrocompactEnabled?: boolean | null
  /** 时间基准微压缩开关（对齐 CC timeBasedMcEnabled） */
  timeBasedMcEnabled?: boolean | null
  /** 时间基准微压缩间隔阈值（分钟 · 对齐 CC timeBasedMcGapMinutes） */
  timeBasedMcGapMinutes?: number | null
  /** 时间基准微压缩保留最近条数（对齐 CC timeBasedMcKeepRecent） */
  timeBasedMcKeepRecent?: number | null
  /** 禁用压缩总闸（对齐 CC disableCompact） */
  disableCompact?: boolean | null
  /** 禁用主动压缩总闸（对齐 CC disableAutoCompact） */
  disableAutoCompact?: boolean | null
  // V54 契约：settings 表新增 11 个压缩数值列（camelCase · 空=null 回落后端默认）
  /** 缓存微压缩触发阈值 · 活跃工具结果超过该阈值（默认 10）触发 cached-MC 删除 */
  cachedMicrocompactTriggerThreshold?: number | null
  /** 缓存微压缩保留数 · 触发时保留最近 N 个工具结果（默认 5） */
  cachedMicrocompactKeepRecent?: number | null
  /** SM 压缩保留尾段最小 token 数（默认 10000） */
  smMinTokens?: number | null
  /** SM 压缩最小正文消息条数（默认 5） */
  smMinTextBlockMessages?: number | null
  /** SM 压缩保留尾段最大 token 数（默认 40000） */
  smMaxTokens?: number | null
  /** 会话笔记提取：累计 token 达到该值才初始化会话笔记 */
  smMinimumMessageTokensToInit?: number | null
  /** 会话笔记提取：两次更新之间至少新增 token 数 */
  smMinimumTokensBetweenUpdate?: number | null
  /** 会话笔记提取：至少隔多少次工具调用更新一次 */
  smToolCallsBetweenUpdates?: number | null
  /** 自动压缩熔断阈值 · 连续失败 N 次（默认 3）后停止尝试 */
  maxConsecutiveAutocompactFailures?: number | null
  /** prompt-too-long（PTL）重试上限（默认 3） */
  maxPtlRetries?: number | null
  /** 压缩流式重试上限（默认 2） */
  maxCompactStreamingRetries?: number | null
  // V61 契约（2026-09-01）：插件配置 DB 化（后端 settings.enabled_plugins / plugin_claude_fallback 列）
  /** 插件启停映射（Record<插件ID, boolean> → settings.enabled_plugins JSON 文本 · 前端插件管理页写入；null = 未配置回落 ConfigStorage 读链） */
  enabledPlugins?: Record<string, boolean> | null
  /** 插件双读开关（settings.plugin_claude_fallback 0/1 · null = 回落默认 true：nexusai DB + CC settings.json 双读合并） */
  pluginClaudeFallback?: boolean | null
  // V72 契约（2026-09-12 provider-custom-headers D6）：提供商自定义请求头的运行时占位符总开关
  /** 按会话展开请求头占位符（settings.allow_dynamic_header_values · 后端列 NOT NULL DEFAULT 1，
   *  即默认**开**）：开 = 值里的会话 ID 占位符替换成当前会话 ID；关 = 统一发固定值 nexusai-static。
   *  null/undefined = 未见该字段（后端 DTO 尚未透出时即为该态），前端按默认开处理。 */
  allowDynamicHeaderValues?: boolean | null
  // appName 通道契约（2026-09-23 用户拍板「跟着 appName 走」）：GET /settings 的**只读**出站字段
  /** 当前应用名 = 自有根目录名去掉前导点（后端 spring.application.name ⇒ 如 nexusai / nexusai-scene）。
   *  ⚠️ **只读**：后端 PUT 的入参类型是 SettingsDto（无此字段），回传会被静默忽略 —— 前端不得把它当可写配置。
   *  用途：拼自有根目录标记（权限弹窗「编辑配置目录」档位）与启动页日志路径。 */
  readonly appName?: string | null
  /** 当前自有配置根绝对路径（后端 = `{user.home}/.{appName}`，如 C:\Users\x\.nexusai-scene）。
   *  ⚠️ **只读**：同 {@link appName}（PUT 入参无此字段，回传被忽略）。 */
  readonly configHome?: string | null
}

/** PUT /api/v1/settings 部分更新请求 · 后端 merge 策略：仅覆盖非 null 字段。
 *
 *  ⚠️ **不含**只读的 `appName` / `configHome`（GET 出站专用 · 后端 `SettingsController.update`
 *  的入参类型是 `SettingsDto`，回传会被静默忽略）—— 故在**类型层封死**，让「不小心把它当可写配置
 *  写回去」在编译期就报错，而不是静默被后端丢弃（F2）。 */
export type UpdateSettingsRequest = Partial<Omit<AppSettings, 'appName' | 'configHome'>>

/**
 * 模型档位角色（settings 的 11 个「档位模型」字段）。
 *
 * <p><b>wire 名 = 后端 `ModelTierRole` 枚举的 wire</b>（`main` / `fast` / …）——
 * 前后端各有一份类型，但**值必须一一对应**，前端不得自行另起一套 key。
 *
 * <p><b>为什么需要独立的一层</b>：`PUT /settings` 的 merge 契约是「`null` = 不覆盖」
 * ⇒ 用 PUT **无法**表达「把某个档位清空」。清空走独立的 DELETE 端点
 * （`DELETE /settings/model-tiers/{role}`），语义与覆盖相反。
 */
export type ModelTierRole =
  | 'main' | 'fast' | 'strong' | 'medium' | 'weak' | 'subagent'
  | 'fallback' | 'multimodal' | 'tts' | 'asr' | 'classifier'
  | 'embedding' | 'rerank'

// ---- /context analyze（后端 ContextAnalyzeController）----
export interface ContextAnalyzeRequest {
  customSystemPrompt?: string
  appendSystemPrompt?: string
}

/**
 * 一个 token 数值的**来源**（后端 `TokenSource` · wire 上为小写字符串）。
 *
 * - `api` —— 服务端真实计数：数值可直接相信，界面**不加角标**；
 * - `estimate` —— 本地估算（tiktoken / `round(len/4)`）：数值旁标「估算」；
 * - `unavailable` —— **算不出来**：数值为 `null`，界面显示「—」+「不可用」（⛔ 不显示 0）。
 *
 * ⚠️ 「算不出来」（`tokens === null`）与「真的是 0」（`tokens === 0`）是两回事：
 * 前者是「这项数字没能统计出来」（成因不一定在提供商侧 —— 也可能是本地估算出错或本地读不到技能清单，
 * 具体成因由 `unavailableCause` 下发），后者是「确实没有内容」——后端保证两者在 wire 上可区分。
 *
 * ⚠️ 来源由后端**实际装配的计数客户端**决定，⛔ 不要在前端按 `Provider.type` 猜：
 * 计数客户端 bean 在构造期求值一次，用户切提供商后不会重建；且 `type: anthropic` 的
 * 第三方兼容商恰恰就是「没有这个计数接口」的那批。
 */
export type ContextTokenSource = 'api' | 'estimate' | 'unavailable'

/**
 * 分类行「不可用」（`tokens === null`）的**成因**（后端 `UnavailableCause` · wire 为小写字符串）。
 *
 * ⚠️ `tokenSource === 'unavailable'` 只说明「算不出来」，**说不清是哪一侧的原因**；面板的悬停提示
 * 必须按成因选，否则会把用户指向一个结构上不可能的原因。⇒ 成因由后端下发，⛔ 不要在界面上按
 * `categories[].name` 反推（名字是显示文案，后端本地化过、日后可能再改）。
 *
 * - `provider` —— 提供商侧：服务端计数接口缺失 / 调用失败（**只有实际走服务端计数的行**才可能这样，
 *   即产生该行数值的是 anthropic 计数客户端时）；
 * - `local` —— 本地：**技能清单读不到**（技能 frontmatter 恒为本地粗估，全程不经提供商）；
 * - `localEstimate` —— 本地：**本地估算这一步出错**（非 anthropic 提供商的系统提示词 / MCP 工具 /
 *   记忆文件三行走本地估算，失败时数值为 `null`，与提供商无关）；
 * - `derived` —— 该行是**扣减/合成**值（内置工具 − 技能），成因不在单侧，故面板不归因。
 *
 * ⚠️ `local` 与 `localEstimate` 是**两件事**（前者=技能清单/文件读不到，后者=本地估算器自己出错）——
 * 面板⛔不得共用同一句文案，也不要拿 `local` 去覆盖 `localEstimate`。
 */
export type ContextCategoryUnavailableCause = 'provider' | 'local' | 'localEstimate' | 'derived'
/** 分节明细 · `tokens === null` = 该分节算不出来（配合 `tokenSource === 'unavailable'`） */
export interface ContextSystemPromptSection { name: string; tokens: number | null; tokenSource: ContextTokenSource }
/** 记忆文件明细 · `tokens === null` = 该文件算不出来 */
export interface ContextMemoryFile { path: string; type: string; tokens: number | null; tokenSource: ContextTokenSource }
/**
 * 展示分类 · `tokens === null` = 该分类算不出来（此时该分类仍会返回，界面才有处渲染「—」）。
 *
 * ⚠️ `name` 是**显示名**（可供改名/本地化），⛔ 界面逻辑不得按它分支；要区分行的语义请用
 * `unavailableCause` 这类机器字段。
 */
export interface ContextAnalyzeCategory {
  name: string
  tokens: number | null
  color?: string | null
  tokenSource: ContextTokenSource
  /** 该行不可用的成因（仅有 `tokens === null` 时有值；数值正常的行为 `null`/省略）· 面板据此选提示文案 */
  unavailableCause?: ContextCategoryUnavailableCause | null
}
/**
 * 技能统计。
 * ⚠️ `tokensSource` 是 **token 数值的来源**（正常恒为 `'estimate'`：技能 frontmatter 一律按
 * `round(len/4)` 本地粗估，与提供商无关；技能清单加载失败时为 `'unavailable'`）；它**不是**
 * 技能来源 —— 技能来源是 `skillFrontmatter[].source`（userSettings/plugin）。两者不可混为一谈。
 *
 * ⚠️ `totalSkills` / `includedSkills` 可为 `null` = **技能数未知**（清单加载失败，连有几个技能都不
 * 知道）。⛔ 不要把它当 0 渲染「技能数 0 / 0」——那会和同一行的「— 不可用」自相矛盾
 * （0 说「确实没有」，角标说「不知道」）。
 */
export interface ContextAnalyzeSkills {
  totalSkills: number | null
  includedSkills: number | null
  tokens: number | null
  tokensSource: ContextTokenSource
}
export interface ContextAnalyzeResponse {
  /** 系统提示词总 token · `null` = 算不出来（界面显示「—」） */
  systemPromptTokens: number | null
  systemPromptTokensSource: ContextTokenSource
  systemPromptSections: ContextSystemPromptSection[]
  /** CLAUDE.md / 记忆文件段总 token · `null` = 算不出来 */
  claudeMdTokens: number | null
  claudeMdTokensSource: ContextTokenSource
  memoryFiles: ContextMemoryFile[]
  /** 内置工具 schema 计数 · `null` = 算不出来 */
  builtInToolTokens: number | null
  builtInToolTokensSource: ContextTokenSource
  /** MCP 工具 schema 计数 · `null` = 算不出来 */
  mcpToolTokens: number | null
  mcpToolTokensSource: ContextTokenSource
  /** 技能统计 · 可选（**确实没有技能**时后端省略该键；算不出来时仍会返回） */
  skills?: ContextAnalyzeSkills | null
  /**
   * 展示分类（name/tokens/color · builtInToolTokens 扣减值承载）· 可选。
   * ⚠️ `name` 是**中文**类别名（「系统提示词」「内置工具（不含技能）」「MCP 工具」「记忆文件」「技能」）——
   * 后端已本地化（有意偏离上游英文名），前端⛔不要再按名字（英文或中文）匹配：名字是显示文案，
   * 会随改名/本地化变动；要按行分支请用 `unavailableCause` 这类机器字段。
   */
  categories?: ContextAnalyzeCategory[] | null
}

// ---- Workflow 运行（后端 WorkflowController · status 已小写归一）----
/** workflow run 进度（对齐后端 WorkflowRunDto · status 已小写归一） */
export interface WorkflowRunDto {
  runId: string
  workflowName: string
  status: 'running' | 'completed' | 'failed' | 'killed'   // 后端大写枚举已归一小写
  phases: Array<{ title: string; status: 'running' | 'done' }>
  declaredPhases: string[]
  currentPhase: string | null
  agents: Array<{
    id: number
    label: string | null
    phase: string | null
    status: 'running' | 'done'
    resultKind?: string      // ok | skipped | dead
    outputShape?: 'text' | 'object'
    model?: string
    tokenCount?: number
    toolCount?: number
  }>
  agentCount: number
  returnValue?: unknown
  error?: string
  startedAt: number
  description?: string
  updatedAt: number
}

// ---- Session（对齐后端 SessionDto） ----
export interface SessionDto {
  id: string
  model: ModelTag | null
  modelName: string | null
  title: string
  time: string | null
  group: SessionGroup | null
  tabId: string | null
  mainProjectId: string | null
  /** 会话级思考深度（V31 effort_level）· off/low/medium/high/xhigh/max
   *  ⚠️ 'off' = 关闭思考（后端映射 thinking:{type:"disabled"}，且不发 effort），
   *     ⛔ 它不是 effort 档位，别当成 'low' 的别名。 */
  effortLevel: 'off' | 'low' | 'medium' | 'high' | 'xhigh' | 'max' | null
  /** 会话级 ultracode 开关（V32）· ultracode = xhigh effort + workflows 编排（effortLevel 同步 xhigh） */
  ultracodeEnabled: boolean | null
  /** 会话级精简模式（V33 bare_mode）· 精简会话工具列表只显 [Bash, Read, Edit] */
  bareMode: boolean | null
  /** 会话级权限模式覆盖（null = 未覆盖，回落全局 settings.permissionMode） */
  permissionMode?: PermissionMode | null
  /** V58 main_thread_agent · 会话级主线程 agent（专家）· 整轮对话由指定 agent 驱动；null/空串 = 默认模式 */
  mainThreadAgent?: string | null
  messageCount: number | null
  createdAt?: string
  updatedAt?: string
  /** 会话累计花费（元 · sessions.total_cost_yuan V48 持久化）· 底部 token/金额汇总（F5 恢复源） */
  totalCostYuan?: number | null
  /** 会话累计 token（各模型 input+output · model_usage_json 求和）· 底部 token 汇总（F5 恢复源） */
  totalTokens?: number | null
  /** 会话级团队上下文（Team 协作 · GET /sessions/{id} 返回；无 team 为 null） */
  teamContext?: SessionTeamContext | null
  /** 会话级协调者模式覆盖（V75 coordinator_mode）· 三态：null = 未设置（回落全局「协调者模式」开关 →
   *  再回落 feature+env）；true = 本会话强制协调者；false = 本会话强制普通（压过全局开）。
   *  「A 会话是协调者、B 会话不是」的唯一载体（后端 PromptAlignSettingsResolver 逐次按 sessionId 读） */
  coordinatorMode?: boolean | null
  /**
   * [应用选择] 本会话**已启动**的应用（启动后才进 schema）· 三态：
   * `null/undefined` = 未设置（回落后端 `defaultOpen` 集合）；`[]` = 全部停止；数组 = 显式启动集。
   * ⛔ 与「本轮强调」（发送体 `selectedApps`）不是一回事：强调不改 schema、只影响通知文案。
   */
  enabledApps?: string[] | null
  /** [V101] 会话累计缓存命中率（**0-1 比率** · 后端由 `sessions.model_usage_json` 派生，与 usage 记账同源）·
   *  底部「X%（累计）」的**重拉回退源**（实时优先用 complete 事件透传值）；无数据 = null → 不渲染，⛔ 不臆造 0。 */
  cacheHitRate?: number | null
  /** [V283] 左栏置顶标记 · true = 置顶（排在最前独立置顶区）；false/null = 未置顶 */
  pinned?: boolean | null
  /** [V328 session-create] 派生来源会话 id · null = 用户自己建的普通会话；非空 = 由该会话经
   *  SessionCreate 创建。仅用于左栏「派生」标记，⛔ 不作路由/权限判据。 */
  derivedFromSessionId?: string | null
}
export type SessionGroup = 'current' | 'today' | 'yesterday' | 'week'

/** 会话模糊搜索的一页（GET /sessions/search · 标题/id 子串匹配，updated_at 倒序）。 */
export interface SessionSearchPage {
  items: SessionDto[]
  total: number
  page: number
  pageSize: number
}

/**
 * [订阅收窄 2026-11-29] `GET /sessions/active-today`：本地自然日有消息的会话 id。
 *
 * <p>前端常驻订阅面 = 当前会话 + 本列表（不再用全量会话）。
 */
export interface ActiveTodaySessionsResponse {
  ids: string[]
}

// ---- 用量统计（S3 · 对齐后端 GET /api/v1/stats StatsResponse）----
// [V101 读侧重构] 数据源 = `llm_usage_calls` 明细表（唯一真源，聚合下推 SQL，无 rollup 表）；
//   金额一律**元**（后端字段名 costYuan；旧 byModel.costUSD 与 anthropic 标志已删除）。

/** 按天聚合单条（后端 StatsService byDay · date=yyyy-MM-dd = **调用发生日**）·
 *  [V101] 归组口径从「会话创建日」改为 `started_at` 的本地日期（同一批调用按实际发生日归组，
 *  与区间过滤同源）；区间过滤可依赖字符串比较（started_at 统一 ISO-8601 带偏移写入，见 V101 裁定）。 */
export interface StatsByDay {
  date: string
  /** 该日明细行数（llm_usage_calls 每 call 一行，含失败/中断尝试） */
  calls: number
  tokenCount: number
  costYuan: number
}
/** 按模型聚合单条（后端 StatsService byModel · model=模型全名 provider/model · 数据源同 byDay）。 */
export interface StatsByModel {
  model: string
  /** 明细行数（每次 LLM 调用一行） */
  calls: number
  inputTokens: number
  outputTokens: number
  /** 缓存读 token（**单列展示**；是否已含在 inputTokens 内由后端按 provider 协议判定，前端不再自行分派） */
  cacheReadInputTokens: number
  cacheCreationInputTokens: number
  /** 该行 token 合计（**后端单点给出**）。[V101] 前端删除「按 provider type 自行分派 anthropic/deepseek
   *  四则运算」的旧逻辑（`modelRowTotal`）：算法上收到后端 ContextUsageCalculator，前端重复实现只会漂移。 */
  totalTokens: number
  /** 该模型花费（元）· == costInput + costOutput + costCacheRead + costCacheWrite */
  costYuan: number
  /** 成本分项（元）：输入 / 输出 / 缓存读（命中·省钱的那部分）/ 缓存写；无价格配置时为 0（非 null） */
  costInput: number
  costOutput: number
  costCacheRead: number
  costCacheWrite: number
  /** 缓存命中率 **0-1 比率**（后端协议分派单点）· 分母为 0（无 prompt token）时后端给 **null**
   *  → 展示侧不渲染（不臆造 0）。 */
  cacheHitRate: number | null
}
/** 全量总览（后端 StatsService totals · `llm_usage_calls` 明细聚合 · 全会话）。 */
export interface StatsTotals {
  sessionCount: number
  /** 明细行数（每次 LLM 调用一行，含失败/中断尝试） */
  calls: number
  tokenCount: number
  inputTokens: number
  outputTokens: number
  /** 缓存读 token（单列；并入 token 合计会双计 → 保持分列展示） */
  cacheReadTokens: number
  /** 缓存写 token（同上） */
  cacheWriteTokens: number
  /** 总花费（元）· == costInput + costOutput + costCacheRead + costCacheWrite + legacyCostYuan */
  costYuan: number
  /** 成本分项（元 · 恒有值，无数据 = 0.0）：输入 / 输出 / 缓存读 / 缓存写 */
  costInput: number
  costOutput: number
  costCacheRead: number
  costCacheWrite: number
  /** 输入侧「无缓存价」对照成本（元 · 后端分项口径，用于算缓存到底省了多少） */
  costNoCacheInput: number
  /** 缓存节省金额（元 · 缓存读链路相对按无缓存价计费省下的钱 · 后端口径）· 0 = 无节省（不渲染该卡） */
  cacheSavingsYuan: number
  /** 缓存命中率 **0-1 比率**（后端协议分派）· 分母为 0 时 null → 不渲染 */
  cacheHitRate: number | null
  /** token 数为估算（provider 未上报 usage）的调用数 · 不可当账单 */
  estimatedCalls: number
  /** 被取消 / 流中断的调用数 */
  abortedCalls: number
  /** 失败的调用数 */
  failedCalls: number
  /** [V101] 历史行数（分项列为 NULL 的 LEGACY 行）· 单列统计，**不摊分、不伪造** */
  legacyCalls: number
  /** [V101] 历史行金额合计（元）· 与分项口径分开呈现（有值才显示） */
  legacyCostYuan: number
}
/** GET /api/v1/stats 的时间区间（`from`/`to` = ISO-8601 带偏移文本，与 `started_at` 同格式/同字典序，
 *  区间过滤 = 字符串比较 → 可用 idx_llm_usage_calls_started_at）。null = 该端未传（全量）。 */
export interface StatsRange {
  from: string | null
  to: string | null
  /** 本次请求是否带区间过滤（false = 全量查询，页面上所有数字均为全量） */
  filtered: boolean
}

/**
 * 按调用类型聚合单条（后端 StatsService.CategoryStat · 数据源 `llm_usage_calls` 每 call 明细表）。
 *
 * <p>与 byModel 的区别：byModel 回答「哪些模型烧钱」，本维度回答「**哪类调用**烧钱」
 * （主对话 / 子代理 / 压缩 / 后台 / 旁路 …）—— 旧单点统计看不到子代理与旁路调用。
 *
 * <p>质量标志（estimated/aborted/failed）单独计数：`estimatedCalls` 的 token 是估算值
 * （不可当账单），`abortedCalls` 是被取消/流中断的尝试（上游可能仍计费），`failedCalls` 是失败尝试。
 */
export interface StatsByCategory {
  /** 调用类型（后端 UsageCategory 枚举名：MAIN/SUBAGENT/TEAMMATE/COMPACT/BACKGROUND/HOOK/SIDE_CALL/CLASSIFIER/UNKNOWN） */
  category: string
  /** 明细行数（每次尝试一行，含失败/中断尝试） */
  calls: number
  inputTokens: number
  outputTokens: number
  /** 缓存读 token（**不含在 inputTokens 内**时才有意义 · 展示单列，不计入行 token 合计以防双计） */
  cacheReadTokens: number
  /** 缓存写 token（同上） */
  cacheWriteTokens: number
  costYuan: number
  /** token 数为估算（provider 未上报 usage）的调用数 · 不可当账单 */
  estimatedCalls: number
  /** 被取消 / 流中断的调用数 */
  abortedCalls: number
  /** 失败的调用数 */
  failedCalls: number
  streamCalls: number
  nonStreamCalls: number
}

/**
 * 按 agent 层级聚合单条（后端 StatsService.AgentStat · 数据源同 byCategory）。
 *
 * <p>`parentAgentId` + `depth` 表达层级：可直接重建「会话 → 主 agent → 子代理 → 嵌套子代理 / 旁路」
 * 的花费树（后端按 depth 升序返回，父在前）。
 */
export interface StatsByAgent {
  agentId: string
  /** 该 agent 的调用类型（同 StatsByCategory.category） */
  category: string
  /** 父 agent id（主 agent / 无父为 null） */
  parentAgentId: string | null
  /** 层级深度（主 agent = 0） */
  depth: number
  /** 归属标签（后端归属链上的 label · 可为 null，此时展示类型名）。**子代理/fork/队友节点 = 该次
   *  任务的名称**（CC AgentTool `description`，与任务注册表同源），取不到才回落 agent 类型名。 */
  label: string | null
  calls: number
  inputTokens: number
  outputTokens: number
  cacheReadTokens: number
  cacheWriteTokens: number
  costYuan: number
  estimatedCalls: number
  abortedCalls: number
  failedCalls: number
  streamCalls: number
  nonStreamCalls: number
}

/**
 * 会话级用量总计（后端 `StatsService.SessionUsageTotals` · `GET /api/v1/sessions/{id}/usage`）。
 *
 * <p>`elapsedMs` = 各次尝试**模型调用耗时**求和 —— ⛔ 不是任务墙钟时长（task 事件的
 * `duration_ms` 才是），两者不得混用同一展示标签。
 */
export interface SessionUsageTotals {
  calls: number
  inputTokens: number
  outputTokens: number
  cacheReadTokens: number
  cacheWriteTokens: number
  costYuan: number
  elapsedMs: number
  estimatedCalls: number
  abortedCalls: number
  failedCalls: number
  streamCalls: number
  nonStreamCalls: number
  // [V101] 末尾新增（既有字段名与顺序不变）：成本分项与缓存口径（分项列可空 → null 不渲染，不臆造 0）
  costInput?: number | null
  costOutput?: number | null
  costCacheRead?: number | null
  costCacheWrite?: number | null
  costNoCacheInput?: number | null
  /** 缓存节省金额（元 · 后端口径） */
  cacheSavingsYuan?: number | null
  /** 缓存命中率 **0-1 比率**（后端协议分派；分母 0 → null） */
  cacheHitRate?: number | null
  /** V101 前的历史行数（分项列为 NULL 的行 · 单列统计，不摊分） */
  legacyCalls?: number | null
}

/**
 * 会话内单个 agent 节点的用量（后端 `StatsService.SessionAgentUsage`）。
 *
 * <p>`taskId` 是**关联键**：等于 task 事件的 `task_id`（后端由 agentId 确定性换算，
 * 前端不得自行解析 agentId 格式）；无法换算（主 agent / 无会话哨兵）→ null。
 * `calls` 是**模型调用次数**（不是工具调用次数）；`elapsedMs` 是模型调用耗时（非任务墙钟时长）。
 */
export interface SessionAgentUsage {
  agentId: string
  taskId: string | null
  category: string
  parentAgentId: string | null
  parentTaskId: string | null
  depth: number
  label: string | null
  calls: number
  inputTokens: number
  outputTokens: number
  cacheReadTokens: number
  cacheWriteTokens: number
  costYuan: number
  elapsedMs: number
  estimatedCalls: number
  abortedCalls: number
  failedCalls: number
  streamCalls: number
  nonStreamCalls: number
  // [V101] 末尾新增（既有字段名与顺序不变 · 行级成本分项与缓存口径）：分项列可空 → null 不渲染
  costInput?: number | null
  costOutput?: number | null
  costCacheRead?: number | null
  costCacheWrite?: number | null
  costNoCacheInput?: number | null
  cacheSavingsYuan?: number | null
  /** 缓存命中率 **0-1 比率**（分母 0 → null） */
  cacheHitRate?: number | null
  legacyCalls?: number | null
}

/** GET /api/v1/sessions/{id}/usage 响应（会话级用量明细 · 记账侧权威值）。 */
export interface SessionUsageResponse {
  sessionId: string
  totals: SessionUsageTotals
  byCategory: StatsByCategory[]
  agents: SessionAgentUsage[]
}

/** GET /api/v1/stats?from=&to= 响应（**明细表 `llm_usage_calls` 为唯一真源** · 聚合下推 SQL）。 */
export interface StatsResponse {
  /** 本次查询的时间区间（from/to 为空 = 全量；filtered=false 时页面数字均为全量口径） */
  range: StatsRange
  totals: StatsTotals
  byDay: StatsByDay[]
  byModel: StatsByModel[]
  /** 按调用类型（llm_usage_calls 明细聚合）。**可选**：后端明细表维度是后加的，
   *  老后端不返回该字段 → 前端按空列表处理（不是「零花费」，是「该后端无此维度」）；新后端恒有（无记录=空数组）。 */
  byCategory?: StatsByCategory[]
  /** 按 agent 层级（llm_usage_calls 明细聚合 · 同上，可选） */
  byAgent?: StatsByAgent[]
}

// ---- Team 协作（/api/v1/teams · 对齐后端 TeamController）----
/** SessionDto.teamContext（会话绑定的团队上下文 · 无 team 为 null） */
export interface SessionTeamContext {
  teamName: string
  teamFilePath?: string | null
  leadAgentId: string
  /** 创建团队的会话 id（STOMP 订阅键 /topic/sessions/{leadSessionId}/team-*） */
  leadSessionId?: string | null
  /** teammates：以 leadAgentId 为键的成员名册 */
  teammates?: Record<string, SessionTeammate> | null
}
/** teamContext.teammates 单成员 */
export interface SessionTeammate {
  name: string
  agentType?: string | null
  cwd?: string | null
}
/** TeamDto.members 单成员（对齐后端 TeamMemberDto） */
export interface TeamMemberDto {
  agentId: string
  name: string
  agentType?: string | null
  model?: string | null
  color?: string | null
  mode?: string | null
  isActive?: boolean
  joinedAt?: string | null
  tmuxPaneId?: string | null
  cwd?: string | null
  backendType?: string | null
}
/** 团队详情（GET/POST/DELETE /api/v1/teams） */
export interface TeamDto {
  name: string
  description?: string | null
  leadAgentId: string
  leadSessionId?: string | null
  members: TeamMemberDto[]
  teammateStatuses?: unknown[] | null
}
/** 收件箱消息（GET /teams/{name}/inbox） */
export interface TeammateMessageDto {
  from: string
  text: string
  timestamp: string
  read?: boolean
  color?: string | null
  summary?: string | null
}
/** STOMP /topic/sessions/{leadSessionId}/team-status 载荷（方案3：按 lead 会话推送） */
export interface TeamStatusEvent {
  type: string
  teamName: string
  eventType: 'created' | 'deleted' | 'member_joined' | 'member_left'
  timestamp?: string
}
/** STOMP /topic/sessions/{leadSessionId}/team-messages 载荷（8 字段 · 方案3：按 lead 会话推送） */
export interface TeammateMessageEvent {
  type: string
  teamName: string
  from: string
  to: string
  text: string
  summary?: string | null
  color?: string | null
  timestamp: string
}
/** POST /api/v1/teams 创建请求 */
export interface CreateTeamRequest {
  teamName: string
  description?: string
  agentType?: string
  sessionId?: string
}
/** 会话创建请求 · mainProjectId 必填（后端 @NotBlank）：空串/null 一律 400，不产生「未绑定会话」 */
export interface SessionCreateRequest { title?: string; model?: ModelTag; modelName?: string; mainProjectId: string }
/** 分叉请求 · throughMessageId = 分叉点所在轮的**最后一条消息**（后端按 messages.seq 截断） */
export interface ForkSessionRequest { throughMessageId: string }
/** 分叉响应 · 新会话 + 复制的消息条数（前端拿到 session 即可插入左栏并跳转） */
export interface ForkSessionResponse { session: SessionDto; copiedMessages: number }
/** 会话更新（PATCH /sessions/{id} · null=不改动，mainThreadAgent 空串=清除） */
export interface SessionUpdateRequest { title?: string; model?: ModelTag; modelName?: string; mainProjectId?: string; bareMode?: boolean; permissionMode?: PermissionMode; /** V58 main_thread_agent · 会话级主线程 agent（专家）· null=不改动，空串=清除 */ mainThreadAgent?: string | null; /** V75 会话级协调者模式覆盖（coordinator_mode）· true/false=显式设置，不传=不改动 */ coordinatorMode?: boolean | null; /** V283 左栏置顶 · true=置顶，false=取消，不传=不改动 */ pinned?: boolean | null; /** [应用选择] 会话级启动集（进 schema 的开关）· null=回落 defaultOpen，[]=全部停止，不传=不改动 */ enabledApps?: string[] | null }
/** GET /agents/list?sessionId={sid} 单条（后端 AgentListDto · agentType 专家列表） */
export interface AgentListItem {
  agentType: string
  whenToUse: string
  source: string
  model?: string | null
  memory?: string | null
  tools?: string[] | null
  color?: string | null
}

// ---- 技能市场（外部 marketplace.json + 本地技能/插件 · remote=true 表示外部市场项）----
/** 市场专家卡片视图（由外部 market 的 ExternalMarketPlugin 映射 · 腾讯 workbuddy 源已删除）
 *  marketId=安装定位标识；useCount 原始数字 / useCountDisplay 展示用文案（如「12.6万次使用」）。 */
export interface MarketExpert {
  /** 市场源侧唯一 id（POST use 路径段用） */
  marketId: string
  /** 专家 agentType（use 后端构造成本地 agent 后写入会话 mainThreadAgent 的值） */
  agentName?: string | null
  /** 展示名（卡片标题） */
  displayName?: string | null
  /** 头像/图标 URL（有则图，无则色块兜底） */
  icon?: string | null
  /** 专业领域/岗位（如「资深后端工程师」） */
  profession?: string | null
  /** 一句话介绍（卡片描述 2 行截断） */
  description?: string | null
  /** 标签（卡片底部 chips） */
  tags?: string[] | null
  /** 技能分类（聚合分类胶囊用） */
  categories?: string[] | null
  /** 使用次数原始值（展示用 useCountDisplay，排序可用它） */
  useCount?: number | null
  /** 展示用使用量文案（如「12.6万次使用」） */
  useCountDisplay?: string | null
  /** 是否已内置预装（远端列表也标「已安装」） */
  preinstalled?: boolean | null
  /** 是否精选/推荐置顶 */
  featured?: boolean | null
  /** 远端来源标识 */
  remote?: boolean
  /** 版本号（判定市场是否有更新） */
  version?: string | null
  /** 市场条目内容指纹（与本地已装目录比对判定更新） */
  fingerprint?: string | null
  /** 最近一次上架时间（ISO 8601） */
  publishedAt?: string | null
  // ---- [skill-market v4 2026-11-01] 开发者（useCount 上方已存在，不重复声明）----
  /** 开发者名（后端缺省填「数字公司开发组」） */
  authorName?: string | null
  /** 是否认证发布者 */
  authorVerified?: boolean | null
  /** 开发者头像 URL */
  authorAvatarUrl?: string | null
  /** 开发者邮箱 */
  authorEmail?: string | null
}
/** 市场技能卡片视图（外部 marketplace / 本地技能共用） */
export interface MarketSkill {
  marketId: string
  /** 技能命令名（如 todo-write） */
  name?: string | null
  displayName?: string | null
  icon?: string | null
  description?: string | null
  /** 技能分类（聚合「全部」胶囊过滤用） */
  categories?: string[] | null
  /** 使用示例（description 下方的示例短语，骨架未用可后续展示） */
  examples?: string[] | null
  /** 是否已内置预装 */
  preinstalled?: boolean | null
  remote?: boolean
  /** 市场条目内容指纹（与本地已装目录指纹比对 → 判定「有更新」） */
  fingerprint?: string | null
  /** 版本号（详情页「版本」格 · 本机技能无此信息时为 null） */
  version?: string | null
  /** 最近一次上架时间（ISO 8601 · 本机技能无此信息时为 null） */
  publishedAt?: string | null
  // ---- [skill-market v4 2026-11-01] 统计与开发者（卡片/详情页展示）----
  /** 使用次数（原始整数 · null = 市场无此项统计 ⇒ 不渲染，⛔ 不显示 0） */
  useCount?: number | null
  /** 下载次数（同上） */
  downloadCount?: number | null
  /** 开发者名（后端保证非空 —— 缺省填「数字公司开发组」） */
  authorName?: string | null
  /** 是否认证发布者（true 才渲染认证图标） */
  authorVerified?: boolean | null
  /** 开发者头像 URL（null → 用名字首字母色块） */
  authorAvatarUrl?: string | null
  /** 开发者邮箱（详情页「关于开发者」展示） */
  authorEmail?: string | null
}
/** 市场连接器卡片视图（外部 marketplace） */
export interface MarketConnector {
  marketId: string
  /** 连接器名（如「Notion」「GitHub」） */
  name?: string | null
  /** 权限范围说明（description 合成用） */
  scope?: string | null
  /** 状态（如 available/installed） */
  status?: string | null
  /** 鉴权类型（如 OAuth2 / API Key） */
  authType?: string | null
  /** 是否已连接（「已安装」判定） */
  isConnected?: boolean | null
  remote?: boolean
}
/** GET /api/market/external 单插件（后端 ExternalPluginDto · 自建 MinIO 市场插件） */
export interface ExternalMarketPlugin {
  /** 插件英文标识（marketplace.json entry.name，安装定位用） */
  name: string
  /** 中文展示名 */
  displayName?: string | null
  /** 描述 */
  description?: string | null
  /** 版本号 */
  version?: string | null
  /** 分类（expert / skill / connector，前端分流到 Tab） */
  category?: string | null
  /** 标签 */
  tags?: string[] | null
  /** 创建时间（ISO 8601 · 市场条目初始创建时间） */
  createdAt?: string | null
  /** 最近一次上架时间（ISO 8601 · 旧数据可能为空） */
  publishedAt?: string | null
  /** 内容指纹 sha256:...（上架时写入；较早的数据可能为空） */
  fingerprint?: string | null
  // ---- [skill-market v4 2026-11-01] 市场真实统计（来自 stats.json · 原始整数）----
  /** 使用次数 · null = 市场无此项统计 */
  useCount?: number | null
  /** 下载次数 · null = 市场无此项统计 */
  downloadCount?: number | null
  // ---- [skill-market v4 2026-11-01] 开发者（后端缺省填「数字公司开发组」）----
  /** 开发者名（后端保证非空） */
  authorName?: string | null
  /** 是否认证发布者 */
  authorVerified?: boolean | null
  /** 开发者头像 URL（null → 首字母色块） */
  authorAvatarUrl?: string | null
  /** 开发者邮箱 */
  authorEmail?: string | null
  /** 卡片图标 URL（[2026-11-23 市场图标] 可选 · null/加载失败 → 名字首字母色块） */
  icon?: string | null
}
/** GET /api/market/external 响应（后端 ExternalMarketDto · 自建 MinIO 市场） */
export interface ExternalMarket {
  /** 市场名 */
  name: string
  /** 市场所有者 */
  owner?: string | null
  /** 市场描述 */
  description?: string | null
  /** 插件列表（category 分流） */
  plugins: ExternalMarketPlugin[]
}
/** POST /api/plugins/install 响应（后端 PluginInstallResult） */
export interface PluginInstallResult {
  /** 是否安装成功 */
  success: boolean
  /** 结果消息（中文；失败含原因） */
  message: string
  /** 已安装插件标识（name@marketplace） */
  pluginId?: string | null
  /** 插件名 */
  pluginName?: string | null
  /** 安装 scope */
  scope?: string | null
}

// ---- Todo 清单（TodoWrite 工具 · GET /sessions/{id}/todos + STOMP /topic/sessions/{sessionId}/todos）----
/** Todo 状态（对齐后端 TodoItem.status） */
export type TodoStatus = 'pending' | 'in_progress' | 'completed'
/** 单个 todo 项 */
export interface TodoItem {
  content: string
  status: TodoStatus
  /** 进行中文案（如「正在执行任务一」）；pending/completed 可空 */
  activeForm?: string | null
}
/** GET /sessions/{id}/todos 响应 · 后端 TodoStatusController.TodoSnapshotDto（单会话快照，非 Record） */
export interface TodoSnapshotDto {
  /** 主桶 todoKey（= 会话 id） */
  todoKey?: string | null
  /** 主桶 todo 数组（status 已小写） */
  todos?: TodoItem[] | null
  /** 读侧快照时刻（ms） */
  updatedAt?: number | null
  /** 全部桶键（含子 agent UUID 桶 · 前端仅渲染主桶） */
  availableTodoKeys?: string[] | null
}
/** 兼容：旧 Record 形态（STOMP 事件曾按此设计；现 REST 用 TodoSnapshotDto，此类型保留供历史引用） */
export type TodosByKey = Record<string, TodoItem[]>
// ---- 任务清单合并端点（GET /tasks/list · TaskCreate V2 + TodoWrite V1 互斥）----
/** TaskCreate 任务项（v2Tasks）· 对齐后端 TaskItem */
export interface TaskItem {
  id: string
  subject: string
  description?: string | null
  /** 进行中文案（如「正在执行任务一」） */
  activeForm?: string | null
  /** 任务所有者 agent 名（对齐 CC Task.owner；TaskUpdate 设 owner 后透出） */
  owner?: string | null
  status: TodoStatus
  /** 阻塞该任务的任务 id 列表 */
  blocks?: string[]
  /** 该任务依赖的任务 id 列表 */
  blockedBy?: string[]
  metadata?: Record<string, unknown> | null
}
/** GET /tasks/list?sessionId 响应 · 任务清单合并快照（TaskCreate V2 + TodoWrite V1 · V1/V2 互斥，一方恒空） */
export interface TaskListSnapshotDto {
  /** 任务清单归属（= 会话 id） */
  taskListId: string
  /** TaskCreate 任务（V2 文件）· 与 v1Todos 互斥 */
  v2Tasks: TaskItem[]
  /** TodoWrite 任务（V1 sessions.todos）· 与 v2Tasks 互斥 */
  v1Todos: TodoItem[]
  /** 读侧快照时刻（ms） */
  updatedAt?: number | null
}
/** STOMP /topic/sessions/{sessionId}/todos 载荷（整体替换：收到事件直接 set，不增量） */
export interface TodoUpdateEvent {
  type: string
  sessionId?: string | null
  todoKey?: string | null
  todos?: TodoItem[] | null
  updatedAt?: number | null
}

// ---- 会话工具（GET/PATCH /sessions/{id}/tools · 会话级临时禁用）----
/** 工具分类（后端 SessionToolCategory.of 判定 · 前端只消费不推导） */
export type SessionToolCategory = 'CU' | 'KB' | 'BR' | 'MCP' | 'IM' | 'SYS'
/** 单个会话工具状态（对齐后端 SessionToolDto · 被禁工具仍在列表，disabled=true 供恢复） */
export interface SessionToolDto {
  /** 工具名（如 Bash/Read/Agent · PATCH 路径段） */
  name: string
  /** 展示名（如「Bash（终端）」） */
  userFacingName: string
  /** 分类：CU=电脑操作 / KB=知识库 / BR=浏览器控制 / MCP=第三方 MCP / IM=IM 工具 / SYS=系统工具 */
  category: SessionToolCategory
  /** 工具描述原文（后端不截断 · 前端按行数截断展示） */
  description: string
  /** 是否已禁用（bare 模式仅 Bash/Read/Edit 可见） */
  disabled: boolean
  /** MCP server 名（category=MCP 时非空，如 rea；其余分类为 null）· 老后端无此字段 */
  mcpServer?: string | null
}
/** PATCH /sessions/{id}/tools/{toolName} 请求体（注意非 toggle，enabled=false 禁用 / true 恢复） */
export interface SessionToolPatchRequest {
  enabled: boolean
}
/** PATCH /sessions/{id}/tools 请求体（按分类批量启用/禁用 · 返回整表） */
export interface SessionToolCategoryToggleRequest {
  category: SessionToolCategory
  enabled: boolean
  /** 可选 · MCP server 名（仅 category=MCP 合法；不传 = 整个 MCP 分类） */
  mcpServer?: string
}

// ---- ChatMessage（对齐后端 ChatMessageDto，重构现有 mock 形状） ----
export type Role = 'user' | 'assistant' | 'system' | 'tool'
export type FinishReason = 'stop' | 'length' | 'tool_calls' | 'content_filter' | 'error'
export interface ToolCallDto {
  id: string | null
  name: string | null
  arguments: string | null   // JSON 字符串，前端 JSON.parse
  result: string | null
  isError: boolean | null
  /** 工具调用耗时（毫秒）· 后端 message.tool_result 事件携带 */
  durationMs?: number | null
}
/**
 * [content-blocks] 一条 assistant 消息的**有序**内容块（对齐 CC transcript 的
 * `message.content[]`：text / thinking / tool_use）。
 *
 * <p><b>WHY 需要它</b>：一轮里「文本 A → 工具 1/2 → 文本 B → 工具 3/4」的真实时序，
 * 旧 DTO（`content` + `toolCalls` 两个平铺字段）结构上存不下 ⇒ 前端只能按固定模板
 * 「思考→旁白→工具→正文」渲染，顺序丢失。
 *
 * <p>`tool_result` 不在这里：它在下一轮 user 行（CC 同款），前端靠 `tool_use.id` ↔
 * `ChatMessageDto.toolCalls[].id` 关联已落库的结果。
 *
 * <p>老消息该字段缺省/null ⇒ 前端走旧 JSX 分支（⛔ 不为历史数据伪造块）。
 */
export interface ContentBlockDto {
  type: 'text' | 'thinking' | 'tool_use'
  /** type='text' */
  text?: string | null
  /** type='thinking'（原文；signature 是 Anthropic 多轮回传签名，前端不渲染） */
  thinking?: string | null
  signature?: string | null
  /** type='tool_use' */
  id?: string | null
  name?: string | null
  /** type='tool_use' 的入参（对象；已序列化时也可能是字符串） */
  input?: unknown
  /** 该块在模型 API content 数组里的下标（CC apiBlockIndex · 排序兜底/对账用） */
  apiBlockIndex?: number | null
}
/** 压缩边界元数据（compact_boundary / microcompact_boundary 消息携带 · 后端透传）
 *
 *  <p>[死字段清理] 原声明的 `postTokens` / `summary` 已删：后端
 *  `CompactBoundaryMessage.toCompactMetadataMap` 从不 put 这两个 key（CC 的 compactMetadata
 *  也没有它们），前端读点结构上永取不到值。压缩摘要正文改由轨迹视图经「边界↔摘要配对」
 *  （`utils/compactPairing.ts`）读取。 */
export interface CompactBoundaryMetadata {
  /** 压缩前 tokens（CC original: compactMetadata.preTokens） */
  preTokens?: number | null
  /** IMP2-14 · 被总结的消息条数（CC original: compactMetadata.messagesSummarized）
   *  （后端 CompactBoundaryMessage.toCompactMetadataMap 有值才 put → 可能缺省） */
  messagesSummarized?: number | null
  [key: string]: unknown
}
/** snip 裁剪边界元数据（snip_boundary 消息携带 · 后端透传） */
export interface SnipBoundaryMetadata {
  /** 被 snip 移除的消息 id 列表（「已裁剪 · 移除 N 条」展示用） */
  removedUuids?: string[] | null
  [key: string]: unknown
}
/** [P2-15] Stop hook 摘要行载荷（前端实时行专用 · 后端 /topic/tasks 出站，不落 DB、不进模型上下文）。
 *  字段对齐 CC {@code SystemStopHookSummaryMessage}（utils/messages.ts:4838-4866）。 */
export interface StopHookSummaryPayload {
  /** 本轮 Stop 事件上执行的 hook 总数（CC hookCount） */
  hookCount: number
  /** hook 标签（CC hookLabel）；Stop/SubagentStop 生产形态为 null/空 → 非 label 摘要 */
  hookLabel?: string | null
  /** hook 错误列表（CC hookErrors · 非空才展示） */
  hookErrors: string[]
  /** 是否阻止继续（CC preventedContinuation · 真时展示 stopReason） */
  preventedContinuation: boolean
  /** 阻止继续的原因（CC stopReason · 仅 preventedContinuation=true 时有值） */
  stopReason?: string | null
}
/** 知识库问答引用（STOMP type='citations' 推送，与 GET /messages/{id}/citations 同源） */
export interface CitationItem {
  ref_index: number
  chunk_id?: string | null
  knowledge_id?: string | null
  knowledge_base_id?: string | null
  knowledge_title?: string | null
  snippet?: string | null
  chunk_index?: number | null
}

/**
 * [peer-message] 跨会话通知来源（后端结构化输出 `structuredOutput.peer_source` 投影）。
 *
 * <p>来源：跨会话 SendMessage 在目标会话落库时写入的元数据（方案 §3.4）。字段是**他人数据**：
 * 标题只按纯文本展示，不作路由/授权主键；同名标题必须用 `sourceSessionId` 区分。
 *
 * <p>全部可选：旧后端 / 非 peer 行不带该对象；读取侧必须容忍缺字段（规范化读法见
 * `stores/messageTurns.ts` 的 `readPeerSource`，同时兼容 snake_case）。
 */
export interface PeerSourceInfo {
  /** 服务端来源会话 id（稳定地址；展示同名区分用） */
  sourceSessionId?: string | null
  /** 来源会话标题快照（⚠️ 不可信数据：只按文本渲染） */
  sourceTitle?: string | null
  /** 发送方名称（CC envelope 的 from-name；后端当前多用 sourceTitle 承载，
   *  读取侧仅在 sourceTitle 缺失时回落展示它） */
  fromName?: string | null
  /** 来源类型（后端 sourceKind：session / agent / subagent …；前端只做展示分组，不映射权限） */
  sourceKind?: string | null
  /** 源消息 id（跨会话发送的消息本体 id） */
  messageId?: string | null
  /** 来源 endpoint 代次（同一 session 重连后旧代次消息必须可辨） */
  endpointGeneration?: string | number | null
  /** 发送方 attest 的权限模式类（mode-parity 展示用，不继承为接收方模式） */
  fromMode?: string | null
  /** 可回信地址（CC envelope 的 from 属性） */
  from?: string | null
  /** 防循环链（每段一个地址；后端原始 Map 可能是数组或 "a>b>c" 字符串，
   *  读取侧 `readPeerSource` 统一规整为数组后再交给 UI） */
  hopChain?: string[] | null
  /** 入站准入方式（服务端信封：`auto` / `approved`；null/缺失 = 未知，⛔ 不猜） */
  admission?: string | null
  /** 准入理由（`mode-match` / `self-sent` / `user-approved` / `explicit-accept`；可 null） */
  admissionReason?: string | null
  [key: string]: unknown
}

/**
 * 后端统一返回体（CommonResult）· 2026-11-20 起所有给前端的 JSON 都包这一层。
 *
 * <p>成功 = `code === 0 && success === true`；业务失败仍是 HTTP 200，`success === false` +
 * 数字码（423/404/403/500/900…），业务原因在 `data.status`。`msg` 是给用户看的中文文案。
 * 读取侧判据见 `api/peerInboxOutcome.isCommonResult`（旧扁平体的 `code` 是字符串 ⇒ 不误判）。
 */
export interface CommonResultDto<T = unknown> {
  code?: number | null
  msg?: string | null
  data?: T | null
  success?: boolean | null
}

/**
 * [peer-inbox] 待收件（held）项 · 与后端 `PeerInboxController.HeldView` 同形。
 *
 * <p>来源消息在入站策略为 HOLD 时只写入内存 HeldPeerStore（不入队、不唤醒、不进历史），
 * 本端点让用户可见、可「接受一次」或「拒绝」。全部字段是**他人数据**：标题/摘要/正文
 * 只能按纯文本节点渲染，⛔ 不执行 HTML、不作路由主键。
 */
export interface PeerHeldItemDto {
  messageId: string
  /** 目标会话（= 列表接口路径里的 id；服务端归属真源） */
  targetSessionId?: string | null
  /** 来源会话 id（同名标题靠它区分；展示时与标题同屏） */
  fromSessionId?: string | null
  /** 来源展示名（后端信封的 from-name；可作标题回落） */
  fromName?: string | null
  /** 来源会话标题快照（旧投影字段；缺失时前端回落到 fromName） */
  fromSessionTitle?: string | null
  /**
   * 来源会话标题（**后端 `HeldView.sourceTitle` 的实际字段名**）。
   *
   * <p>⚠️ 后端 record 第十个分量就叫 `sourceTitle`（见 `PeerInboxController.toView`），
   * 不是 `fromSessionTitle`。两个都认，否则标题恒为空 → 退回 fromName 冒充标题。
   */
  sourceTitle?: string | null
  /** 可回信地址（CC envelope 的 from 属性） */
  fromAddress?: string | null
  /** 发送方 attest 的权限模式串（展示用，不继承） */
  fromMode?: string | null
  /** UI 摘要（可空；缺失时取正文首行） */
  summary?: string | null
  /** hold 原因（`PeerInboundPolicy.Reason` 名称：EXPLICIT_HOLD / MODE_MISMATCH / …） */
  reason?: string | null
  /** 进入 held 的时间（ISO-8601） */
  heldAt?: string | null
  /** 原文（纯文本；缺失/空 = 无正文可展示） */
  body?: string | null
  /**
   * [peer-inbox-seen] 已读时刻（ISO-8601；null/缺失 = 未读）。
   *
   * <p>未读的唯一判据就是本字段为空：`pending && seenAt == null` 才计入角标、才提示音/自动打开。
   * 已读项仍在列表里（还没处理），只是不再提醒。
   */
  seenAt?: string | null
  /** 后端行状态（`pending` / `approved`；若后端透出终态 `rejected`/`declined` 则渲染已拒绝卡） */
  status?: string | null
  /** 来源类别（本批恒 'peer'；事件契约 `sourceKind` 透传，仅展示分组用，不作权限判据） */
  sourceKind?: string | null
  /** 入站准入方式（`auto` / `approved`；pending 行恒 null —— null 显示中性「准入未知」） */
  admission?: string | null
  /** 准入理由（`mode-match` / `self-sent` / `user-approved` / `explicit-accept`；可 null） */
  admissionReason?: string | null
  /** 正文总行数（后端 `HeldView.bodyLines`；缺失 = 不显示规模） */
  bodyLines?: number | null
  /** 正文总字数（后端 `HeldView.bodyChars`；缺失 = 不显示规模） */
  bodyChars?: number | null
}

/**
 * 已读上报 · `POST /sessions/{id}/peer-inbox/seen`。
 *
 * <p>新契约：`CommonResult<PeerInboxSeenResultDto>`（成功 `code:0`）；旧实现直接回 `{updated:n}`。
 * 读取侧两种都认（`api/peerInbox.unwrapData`）。
 */
export interface PeerInboxSeenResultDto {
  updated?: number | null
}

/**
 * 批量拒绝回执载荷 · `POST /sessions/{id}/peer-inbox/reject-all`。
 *
 * <p>新契约：`CommonResult<PeerInboxRejectAllResultDto>`，成功 `code:0`、`data.status='REJECTED'`、
 * `data.rejected=N`；业务失败 `success:false` + 数字码。旧实现是本结构直接当 body、`code` 为字符串。
 */
export interface PeerInboxRejectAllResultDto {
  /** 业务码（**旧实现**字符串码）：成功恒 `REJECTED`；新契约看 `status`/数字码 */
  code?: string | null
  /** 行状态（新契约 `data.status`；批量拒绝成功 = `REJECTED`） */
  status?: string | null
  /** 服务端文案（可选） */
  message?: string | null
  rejected?: number | null
}

/**
 * [peer-inbox-realtime] `peer.inbox.hold` 事件载荷（STOMP `/topic/sessions/{sid}/peer-inbox`）。
 *
 * <p>⚠️ <b>载荷是扁平的</b>（后端直接序列化 `PeerInboxHoldEvent`）：`messageId/targetSessionId/
 * sourceSessionId/sourceTitle/createdAt…` 全在顶层，**没有 `item` 包装**。`item` 只是旧形态回落。
 * 字段名有两套（设计稿 `fromSessionId/fromName/heldAt`，实施契约
 * `sourceSessionId/sourceTitle/sourceKind/receivedAt/createdAt`）⇒ 读取侧必须两种都认，
 * 归一化在 `stores/peerInboxStore.normalizeHoldEventItem`，⛔ 不要在任何调用方各写一套。
 * 计数（pendingCount/unreadCount）只是参考，前端以合并后本地列表重算为准。
 */
export interface PeerInboxHoldEvent extends StreamEventBase {
  type: 'peer.inbox.hold'
  /** 目标会话（= topic 里的 sid；与 store.sessionId 不一致一律丢弃） */
  sessionId?: string | null
  /** 后端契约（扁平载荷）：held 行的 messageId */
  messageId?: string | null
  targetSessionId?: string | null
  sourceSessionId?: string | null
  sourceTitle?: string | null
  sourceKind?: string | null
  fromMode?: string | null
  summary?: string | null
  body?: string | null
  reason?: string | null
  status?: string | null
  /** 进入 held 的时间（后端事件用 `createdAt`，列表接口用 `heldAt`） */
  createdAt?: string | null
  seenAt?: string | null
  /** 旧形态回落：服务端曾把上述字段包一层 item（现网不是这种形状） */
  item?: Record<string, unknown> | null
  pendingCount?: number | null
  unreadCount?: number | null
}

/** 接受/拒绝回执载荷 · 与后端 `PeerInboxController.HeldActionResult` 同形（新契约放在 `data` 里）。
 *
 *  <p>新契约：`CommonResult<PeerHeldActionResultDto>`，成功 `code:0 && success:true`
 *  （拒绝成功 `data.status='REJECTED'`，接受成功 `data.status='ACCEPTED'`）；业务失败仍是 HTTP 200：
 *  `success:false` + 数字码 423/404/403/500/900，真实原因在 `data.status`
 *  （`HELD` / `NO_LIVE_SESSION` / `NOT_FOUND` / `REFUSED` / `NOT_DELIVERED` / `APPROVAL_REJECTED`）。
 *
 *  <p>灰度兼容：后端未更新时仍是扁平体，`code` 为**字符串**（`ACCEPTED/REJECTED/…`），
 *  缺失时回落同义 `status`（见 `api/peerInboxOutcome.normalizeActionOutcome`）。 */
export interface PeerHeldActionResultDto {
  /** 新契约的失败回执载荷不含 messageId（只有 code + message）⇒ 可缺 */
  messageId?: string | null
  /** 行状态：新契约 `data.status` 是业务原因的**唯一**区分来源（404/403 各承载两种） */
  status?: string | null
  /** 业务结果码（**旧实现**字符串码；新契约是数字码，走 `success`/`code` 判读） */
  code?: string | null
  /** 服务端文案（旧实现的业务未达成原因；新契约文案在 `msg`） */
  message?: string | null
  detail?: string | null
  /** 批量拒绝载荷里的结算条数（新契约 `data.rejected`） */
  rejected?: number | null
}

export interface ChatMessageDto {
  id: string
  sessionId: string
  role: Role
  author: string | null
  content: string | null
  reasoning: string | null
  toolCalls: ToolCallDto[] | null
  /** [content-blocks] 有序内容块（见 {@link ContentBlockDto}）。新轮由后端按发生顺序落库；
   *  老消息缺省/null ⇒ 前端走旧渲染模板（不造假块）。 */
  blocks?: ContentBlockDto[] | null
  finishReason: FinishReason | null
  inputTokens: number | null
  outputTokens: number | null
  /** 37 · thinking 耗时（ms）· GET /messages 每消息带出；user/tool 消息 null */
  reasoningDurationMs: number | null
  time: string | null
  createdAt?: string
  toolCallId: string | null
  assistantMessageId: string | null
  subtype: string | null
  /** [agent-notice] SendMessage 协作通知行的 UI 摘要（后端 AgentMessage.summary；
   *  仅 subtype='agent_message' 的行携带，其余缺省）。
   *  ⚠️ 这是**子代理转录**契约字段；跨会话 peer 行的真实摘要在 `structuredOutput.agent_summary`
   *  （主会话 DTO 没有后端顶层 summary 投影，⛔ 不要拿本字段冒充 peer 摘要）。 */
  summary?: string | null
  /**
   * [peer-message] 结构化输出载荷（后端 `ChatMessageDto.structuredOutput` Map 透传）。
   *
   * <p>跨会话行用它承载 `peer_source`（来源元数据）与 `agent_summary`（真实摘要）。
   * 后端 DTO 已出站该字段（非 @JsonIgnore）；旧后端省略 → 读取侧按缺省处理。
   */
  structuredOutput?: Record<string, unknown> | null
  /** [peer-message] 排队来源标记（后端 queued_origin 列读回）：`peer` = 跨会话入站消息。
   *  与 subtype/peer_source 同源，但**不单独作为判定依据**（判定见 messageTurns.readPeerSource）。 */
  queuedOrigin?: string | null
  isMeta: boolean
  /** IMP2-14 · compact 摘要 user 消息标记（CC original: isCompactSummary, messages.ts:465/480）：
   *  true = 该 user 消息是 compact 摘要正文（后端 CompactConversation.buildCompactSummaryMessage 产出，
   *  轨迹视图用它作为「已压缩」标记行的摘要详情来源）。可选：本地乐观构造的消息不带该字段。 */
  isCompactSummary?: boolean
  /** IMP2-14 · 「仅 transcript 可见」标记（CC original: isVisibleInTranscriptOnly, messages.ts:464/479）：
   *  true = 该消息仅在 UI/transcript 展示（shouldShowUserMessage, messages.ts:5115）并带 SDK isSynthetic
   *  事件标记；**严禁据此做模型面过滤** —— auto compact 摘要（compact.ts:643-650）带该标志但必须发给模型。
   *  后端 V70 is_visible_in_transcript_only 列读回；可选：本地乐观构造的消息不带该字段。 */
  isVisibleInTranscriptOnly?: boolean
  isApiErrorMessage: boolean
  apiError: string | null
  error: string | null
  errorDetails: string | null
  /** FNT-TC-01：classifier 自动批准规则（后端 ChatMessageDto.java:155 顶层出站，工具结果消息上携带） */
  matchedRule: string | null
  /** FE-11/F27/CHK-8：附件面（hook_stopped_continuation / tombstone / output_token_usage / background_task_notification 等）；可选避免破坏既有构造点 */
  attachments?: AttachmentMessageDto[] | null
  /** 前端乐观追加的图片附件（base64 直传图 · 发送后立即在用户消息显示缩略图；DB 重拉后端不出站该字段） */
  imageData?: { base64: string; mediaType: string }[] | null
  /** 后端出站图片 id 列表（对齐 ChatMessageDto.imagePasteIds · 重拉后按此批量拉图显示缩略图） */
  imagePasteIds?: string[] | null
  /** 所属 flow 的用户消息 id（user 消息=自身 id；assistant/tool=发起它的用户消息 id · 前端按此分组锚定消息链） */
  userMessageId?: string | null
  /**
   * [排队行序 2026-10-23] 流式区到达序号（仅前端内存，不入 DB）。
   *
   * <p>本轮有实时块时追加的历史行（排队消息被消费、busy 用户消息推送等）由 chatStore 盖上
   * `LIVE_SEQ_BASE + 到达号`，使它们排在「到达时已输出的实时内容」之后、「之后建立的块」之前。
   * 缺省（重拉/落库行）→ 渲染按数组位次（DB 顺序即位置）。
   */
  renderSeq?: number
  /** complete 事件透传：本轮真实 usage（snake_case · 无上报省略） */
  usage?: MessageUsageDto | null
  /** [D1 usage-source] 本条 usage 的来源标记（message.usage 事件的 source 经流式块透传 · 只在前端内存，
   *  不入 DB）：'user' / 'background'；缺省 = 按用户来源计（底部数字过滤用，见 utils/contextUsage）。 */
  usageSource?: string | null
  /** complete 事件透传：会话累计花费（元） */
  totalCostUsd?: number | null
  /** complete 事件透传：按模型 usage 快照（会话累计） */
  modelUsage?: Record<string, ModelUsageEntry> | null
  /** [V101] 本条 assistant **自身**的缓存命中率（0-1 比率 · `message.usage` 事件顶层 `cache_hit_rate`
   *  经流式块透传 · 只在前端内存，不入 DB）· 缺省 = 后端无该值 → 底部不显示「本回合」（⛔ 不臆造 0）。 */
  cacheHitRate?: number | null
  /** [V101] **会话累计**缓存命中率（0-1 比率 · `message.complete` 事件顶层 `cache_hit_rate` 透传）·
   *  缺省 = 不显示「累计」（不臆造 0）。 */
  sessionCacheHitRate?: number | null
  /** complete 事件透传：上下文已用 tokens（**快照口径** · 协议分派） */
  contextTokensUsed?: number | null
  /** complete 事件透传：**窗口相对**剩余百分比（快照口径 · 与 token_warning 的阈值相对口径不同源） */
  percentLeft?: number | null
  /** complete 事件透传：解码耗时（ms · usage.decode_ms 来源 · F4 t/s 速度显示） */
  decodeMs?: number | null
  /** complete 事件透传：模型上下文窗口（tokens · contextWindow 来源 · 模型原始 max_context_tokens） */
  contextWindow?: number | null
  /** 边界消息元数据（role=system + subtype=compact_boundary 携带 · 压缩分界线识别展示用） */
  compactMetadata?: CompactBoundaryMetadata | null
  /** 边界消息元数据（role=system + subtype=microcompact_boundary 携带 · 微压缩分界线识别展示用） */
  microcompactMetadata?: CompactBoundaryMetadata | null
  /** 边界消息元数据（role=system + subtype=snip_boundary 携带 · snip 裁剪分界线识别展示用） */
  snipMetadata?: SnipBoundaryMetadata | null
  /** [P2-15] Stop hook 摘要行载荷（subtype='stop_hook_summary' 的**实时行**携带 ·
   *  /topic/tasks 出站、不落库不进模型 → 仅本次会话存活，F5 后不再有此行） */
  stopHookSummary?: StopHookSummaryPayload | null
  /** 用户附件（PDF/Word/视频/音频/文件 · user 气泡内联胶囊展示 · 点击预览）。
   *  乐观追加带 base64（≤5MB 即时预览）/ path（local-read 大文件本地读）；F5 重拉后端出站 url（内容端点）+ contentId */
  userAttachments?: { type: string; filename: string; mediaType?: string | null; contentId?: string | null; url?: string | null; base64?: string | null; path?: string | null }[] | null
}
/** [dialog-ops-pivot] 对话操作弹窗候选（轻量出站：无正文全文 / 无 tool_calls）。
 *  previewSource = 正文前 2048 字符（服务端截断，与 PREVIEW_SOURCE_CHARACTERS 同值）；
 *  removedAfter = 该消息作为裁剪恢复点时将被删除的非 meta 行数（含自身；口径同 messages/count）。 */
export interface PivotCandidateDto {
  id: string
  createdAt: string
  previewSource: string
  removedAfter: number
}
/** 附件契约（attachment-multimodal）：结构化附件。图片 base64 直传；大 PDF 先 upload 拿 contentId；
 *  local-read 模式（前后端同机）大文件传本地 path 由后端读盘，与 base64/contentId 三选一 */
export interface AttachmentRequest {
  type: 'image' | 'pdf' | 'video' | 'audio' | 'file'
  /** 后端缓存 id（上传/落盘后返回 · 附件表自增 id） */
  contentId?: string
  filename?: string
  mediaType?: string
  /** 图片/小文件直传（≤5MB） */
  base64?: string
  /** 本地绝对路径（local-read=true 前端 Tauri 直传后端同机读盘 · 不 upload） */
  path?: string
}
export interface SendMessageRequest {
  content: string
  modelName?: string
  useFastModel?: boolean
  attachments?: AttachmentRequest[]
  appendSystemPrompt?: string
  fallbackModel?: string
  /** [plan-approval] 本消息的初始权限模式（后端 SendMessageRequest.permissionMode → CLI 槽） */
  permissionMode?: PermissionMode
  /**
   * [应用选择] 本轮**强调**的应用 key（星标）· 只影响给模型的强调通知文案，
   * ⛔ 不改工具 schema（真正进 schema 的是会话级 `enabledApps`）。
   * 缺省 = 本轮无强调；`[]` = 显式无强调。⛔ 字段名冻结，不要改名。
   */
  selectedApps?: string[]
}

/** [批 A5] POST /sessions/{id}/queue/pop 响应 · 对齐 CC PopAllEditableResult
 *  （utils/messageQueueManager.ts:415-419 {text, cursorOffset, images}）的 web 等价物。
 *  - text = 全部【可编辑】排队项文本 + 输入框草稿，`\n` join（CC :455-456 逐字）；
 *  - attachments = 全部弹出项的附件（后端 QueueItem.attachments 原序展开，可直接并入待发 chip 重投）；
 *  无可弹出项 = {text: '', attachments: []}（不是 null / 空体 —— 前端统一按 JSON 解析）。 */
export interface QueuePopResponse {
  text: string
  attachments: AttachmentRequest[]
}
export interface MessageCreatedResponse { userMessageId: string; assistantMessageId: string; streamTopic: string; queued?: boolean }
export interface PartialCompactRequest { messageId: string; direction?: 'from' | 'up_to'; feedback?: string }
export interface PartialCompactResponse { messages: ChatMessageDto[]; conversationId: string }

// ---- 对话裁剪（DELETE /messages/after/{messageId}）· 轻量响应 ----
// ⚠️ 破坏性契约变更：裁剪端点**不再回传全量 messages**（会话万级消息 = 几万条 JSON，序列化/传输
//   本身就是裁剪卡顿的一环）。前端改为裁剪后**重拉窗口**（GET /messages/turns 按轮分页，毫秒级）。
//   PartialCompactResponse 本身未被改动（partial 压缩端点仍在用）。
export interface TrimAfterResponse {
  /** 旋转后的新 conversationId（消息 row key 前缀 → 整列表 remount） */
  conversationId: string
  /** 本次裁掉的消息条数（pivot 起全部，含 pivot 自身） */
  deletedCount: number
}

// ---- STOMP 事件全集（基类 type/sessionId/userMessageId/ts） ----
export type StreamEventType =
  | 'message.chunk' | 'message.complete' | 'message.usage' | 'message.error' | 'message.cancelled' | 'message.user'
  | 'message.tool_call' | 'message.tool_result'   // 占位不发，仅类型占位
  | 'message.boundary'                             // [snip-persist] Snip 裁剪边界（removedUuids → 消息「已裁剪」角标）
  | 'message.insert'                               // [sm-boundary-reload] 服务端插入行（压缩 boundary 行落库即推 → id 幂等插列表尾）
  | 'session.status' | 'session.title'
  | 'permission.request'
  | 'api_retry' | 'files.changed' | 'token_warning'
  | 'task_started' | 'task_progress' | 'task_notification' | 'session_state_changed' | 'tool_use_summary'
  | 'hooks_start' | 'compact_start' | 'compact_end'   // §2 压缩 5 事件（CMP-5，后端事件已产生未出站，先备类型）
  | 'hook_progress'                                   // FE-08 hook 进度消息流（后端未出站，先备类型）
  | 'turn_duration'                                   // F34 turn 时长（后端未生产，先备类型）
  | 'message.tombstone'                               // F27 tombstone（后端未出站，先备类型）
  | 'mcp.connectivity'                                // FM-3 MCP 连接状态（后端未出站，先备类型）
  // 注：task_* 4 类为 /topic/tasks 后台任务事件鉴别名——运行时载荷 type 恒为 'system'（subtype 区分，
  //     见 TaskEventSubtype 与 TaskEvent 族）；tool_use_summary 为独立 type='tool_use_summary'。
  // 注：无 'notification' —— CC 通知是纯客户端 Zustand 状态机（context/notifications.tsx），
  // 无 server→client 推送通道；前端自建本地 useNotifications hook，不订阅后端 topic。

export interface StreamEventBase {
  type: string
  sessionId?: string | null
  userMessageId?: string | null
  ts?: number            // epoch 毫秒
  /**
   * [2026-10-22 对齐 dsh] 会话内单调事件序号（后端 StreamEventSeq 分配，1 起）。
   * 前端据此检测丢帧缺口：`seq > 已见最大 + 1` → 缓冲 + 重拉尾页补齐。
   * 0/缺失 = 旧后端或非会话事件（跳过缺口检测）。
   */
  seq?: number
}
export interface MessageChunkEvent extends StreamEventBase {
  type: 'message.chunk'
  assistantMessageId?: string | null
  delta?: string | null
  reasoning?: string | null
}
/** [snip-persist] Snip 裁剪边界事件 · 后端 replayAndPersist 落库 snip_boundary 时推送，
 *  removedUuids = 被裁剪消息 id 列表 → 前端把对应消息右上角标注「已裁剪」（实时）；F5 由
 *  GET /messages 返回的 boundary 消息（ChatMessageDto.snipMetadata.removedUuids）兜底 */
export interface MessageBoundaryEvent extends StreamEventBase {
  type: 'message.boundary'
  removedUuids?: string[] | null
  summary?: string | null
}
/** [sm-boundary-reload] 服务端插入行事件 · 后端压缩（SM/auto）<b>落库成功</b>时经 stream 通道推「整行」载荷
 *  （本批只含 compact boundary 行，判据 BoundaryReader 单源）→ 前端按 id 幂等插列表尾：分割线**即时**显示，
 *  不必等 turn 收尾 / F5。⚠️ 与 {@link MessageBoundaryEvent}（snip）语义相反：那个只带 removedUuids 给
 *  【已有】行打「已裁剪」角标；本事件携带完整行体 —— boundary 是前端手上没有的【新行】，只能整行插。
 *  userMessageId 恒 null（不承载 turn 归属；前端按行处理，不需要 flow 锚点）。 */
export interface MessageInsertEvent extends StreamEventBase {
  type: 'message.insert'
  /** 要插入的完整消息行（落库返回的归一化 DTO，id 与 DB 同源 = 前端幂等收敛键；时间类字段以重拉为准） */
  messages?: ChatMessageDto[] | null
}
/** 后端推送的 user 消息（cron/Ask 后台落库 prompt · isMeta=true 前端占位不显示，保持 flow 顺序） */
export interface PushedUserMessageEvent extends StreamEventBase {
  type: 'message.user'
  id?: string | null
  content?: string | null
  isMeta?: boolean
}
/** complete 事件本轮 token usage（snake_case · 对齐 CC result.usage） */
export interface MessageUsageDto {
  input_tokens: number
  output_tokens: number
  cache_read_input_tokens?: number
  cache_creation_input_tokens?: number
  server_tool_use?: { web_search_requests?: number; web_fetch_requests?: number }
  service_tier?: string
  cache_creation?: { ephemeral_1h_input_tokens?: number; ephemeral_5m_input_tokens?: number }
  inference_geo?: string
  iterations?: string[]
  speed?: string
  /** 解码耗时（ms · 首 token → 完成 · 对齐后端 firstToken→complete 计时，F4 t/s 速度计算分母） */
  decode_ms?: number | null
}
/** complete 事件按模型 usage 快照（camelCase · 对齐 CC result.modelUsage） */
export interface ModelUsageEntry {
  inputTokens: number
  outputTokens: number
  cacheReadInputTokens: number
  cacheCreationInputTokens: number
  webSearchRequests: number
  costUSD: number
  contextWindow: number
  maxOutputTokens: number
}
export interface MessageCompleteEvent extends StreamEventBase {
  type: 'message.complete'
  assistantMessageId?: string | null
  content?: string | null
  reasoning?: string | null
  finishReason?: FinishReason | null
  inputTokens?: number | null
  outputTokens?: number | null
  /** 37 · thinking 耗时（ms）· 无 reasoning 时后端省略（NON_NULL），故可选 */
  reasoningDurationMs?: number | null
  /** CHK-8/FE-11：附件面（output_token_usage / tombstone / hook_stopped_continuation 等）；后端 complete 事件携带则前端透传 */
  attachments?: AttachmentMessageDto[] | null
  /** 本轮累计 usage（snake_case · 无上报时省略） */
  usage?: MessageUsageDto | null
  /** 会话累计花费（元 · 字段名对齐 CC，值非美元） */
  total_cost_usd?: number | null
  /** 按模型 usage 快照（会话累计 · camelCase） */
  modelUsage?: Record<string, ModelUsageEntry> | null
  /** [V101] 会话累计 tokens（**input+output，不含 cache** · 与 sessions 表 totalTokens 同口径）·
   *  前端据此更新底部「累计 tokens」——⛔ 不再自行对 modelUsage 求和（本地拼装 ≠ 记账口径）。
   *  无数据（NON_NULL）时键省略 → 沿用本地已有值，不得臆造 0。 */
  total_tokens?: number | null
  /** [V101] 会话累计缓存命中率（**0-1 比率** · 逐模型桶按各自协议判定后 Σ命中/Σ分母）·
   *  无数据时键省略 → 不渲染（不臆造 0）。 */
  cache_hit_rate?: number | null
  /** 本轮耗时（Java turn 墙钟近似 · 仅展示） */
  duration_ms?: number | null
  /** 本轮轮数 */
  num_turns?: number | null
  /** 模型上下文窗口（tokens · 回落 1M） */
  contextWindow?: number | null
  /** 上下文已用（input + cache_read + cache_creation · 不含 output） */
  contextTokensUsed?: number | null
  /** 上下文剩余百分比（0-100 · 无 usage 时省略 · 负数 clamp 0） */
  percentLeft?: number | null
  /** [sm-boundary-reload] 本轮是否有压缩结果落库成功（恒出站 primitive）→ finalize 后重拉尾页补对账层
   *  （即时层 = 同点推送的 message.insert boundary 行；失败/未武装分支不置位，防假重拉） */
  compacted?: boolean | null
}
/** 消息级 usage 快照事件（后端每条 assistant 流式结束推 · 消息级完成、非 turn 终态）。
 *  携带该条 usage + 上下文快照 → 前端实时更新缓存%/上下文条；不得当 turn 终态退订（退订只在 message.complete）。
 *
 *  <p>{@code assistantMessageId == null} = **会话级快照覆盖**（后端 P3-b：手动 /compact 成功落库后推
 *  会话级归零快照 used=0/percentLeft=100）。⚠️ 该推送通道
 *  （{@code CompactCommand.registerPostCompactSnapshotPushContext}）当前**生产未接线**（无注册调用方）
 *  → 实际不会下发；前端压缩归零走「/compact 成功后重拉消息」（{@code App.runBuiltin}）而非本事件。 */
export interface MessageUsageEvent extends StreamEventBase {
  type: 'message.usage'
  /** 该条 assistant 消息 id；null = 会话级快照覆盖（见上） */
  assistantMessageId?: string | null
  /** [D1 usage-source] 本条 usage 的来源标记（后端 MessageUsageEvent.source）：'user' = 用户自己的请求
   *  （含 busy-queued 排队消息）；'background' = 后台来源（cron 调度 / 任务通知 run，非用户请求）。
   *  ⚠️ 缺省（旧后端 / 未标记）= 按 'user' 计（展示侧不得静默隐藏既有数据）。 */
  source?: string | null
  usage?: MessageUsageDto | null
  /** 模型上下文窗口（tokens · 模型原始 max_context_tokens，未命中回落 1_048_576） */
  contextWindow?: number | null
  /** 上下文已用（协议分派：Anthropic input+cacheRead+cacheCreate / OpenAI·DeepSeek 仅 input） */
  contextTokensUsed?: number | null
  /** **窗口相对**剩余百分比（0-100 · 无 usage 时省略 · 负数 clamp 0） */
  percentLeft?: number | null
  /** [V101] 该条 assistant 消息**自身**的缓存命中率（**0-1 比率** · 后端协议分派单点）·
   *  无数据（NON_NULL）时键被省略 → 展示侧不渲染，⛔ 不臆造 0。 */
  cache_hit_rate?: number | null
}
export interface MessageErrorEvent extends StreamEventBase {
  type: 'message.error'
  assistantMessageId?: string | null
  code?: string | null
  message?: string | null
}
/** 工具调用开始（契约 #6 · 后端回放推，assistantMessageId=发起轮 assistant id） */
export interface MessageToolCallEvent extends StreamEventBase {
  type: 'message.tool_call'
  assistantMessageId?: string | null
  toolCallId?: string | null
  toolName?: string | null
  /** 已解析参数对象（后端 Map → JSON 对象）；前端 JSON.stringify 转字符串对齐 ToolCallDto.arguments */
  arguments?: Record<string, unknown> | null
}
/** 工具调用结果（契约 #6 · 后端回放推；前端按 toolCallId 匹配卡片填 result/isError） */
export interface MessageToolResultEvent extends StreamEventBase {
  type: 'message.tool_result'
  assistantMessageId?: string | null
  toolCallId?: string | null
  result?: string | null
  isError?: boolean | null
  /**
   * 本次调用耗时（毫秒）。后端 2026-11-13 起在 `message.tool_result` 上带出，
   * 供时间线/工具卡显示「耗时 7s」；旧服务端不传 ⇒ `undefined`（⛔ 不要当 0）。
   */
  durationMs?: number | null
}
export interface MessageCancelledEvent extends StreamEventBase {
  type: 'message.cancelled'
  assistantMessageId?: string | null
}
export interface SessionStatusEvent extends StreamEventBase {
  type: 'session.status'
  status?: 'thinking' | 'streaming' | 'idle'
}
export interface SessionTitleEvent extends StreamEventBase {
  type: 'session.title'
  title?: string
}

// ---- AskUserQuestion（对齐后端 AskUserQuestionTool inputSchema；wire 上承载于 toolInput.questions）----
/** AskUser 问题选项（后端 questionOptionSchema：label/description 必填，preview 可选） */
export interface AskUserQuestionOption {
  label: string
  description: string
  preview?: string
}
/** AskUser 问题（后端 questions item：question/header/options 必填，multiSelect 默认 false） */
export interface AskUserQuestion {
  question: string
  header: string
  options: AskUserQuestionOption[]
  multiSelect?: boolean
  /** 兼容 snake_case 模型输出（部分模型输出 multiple_selection/multi_select 而非 camelCase multiSelect） */
  multiple_selection?: boolean
  multi_select?: boolean
}
/** AskUser 答案：questionText → optionLabel（multi-select 逗号拼接，对齐 CC Record<string,string>） */
export type AskUserAnswers = Record<string, string>
/** AskUser 单问注解（对齐后端 annotationsSchema：preview/notes 可选） */
export interface AskUserAnnotation {
  preview?: string
  notes?: string
}
/** AskUser 注解：questionText → { preview?, notes? } */
export type AskUserAnnotations = Record<string, AskUserAnnotation>

// ---- 权限更新（PermissionUpdate）· 线格式 ----
//
// 后端 `PermissionUpdate` 的 wire 由单点序列化器产出，形状为 CC 的
// discriminatedUnion('type', ...)：
//   addRules / replaceRules / removeRules → {type, rules:[{toolName, ruleContent?}], behavior, destination}
//   setMode                               → {type, mode, destination}
//   addDirectories / removeDirectories    → {type, directories:[...], destination}
//
// 前端**只做原样透传**（弹窗回传 updatedPermissions）——不做任何结构转换，
// 否则等于引入第二份实现。
//
// 注意：`ruleContent` 缺省表示「整个工具」放行（不是空串）。

/** 更新落地位置（后端 Destination.ccLiteral 的逐字取值，大小写敏感） */
export type PermissionUpdateDestination =
  | 'userSettings'
  | 'projectSettings'
  | 'localSettings'
  | 'cliArg'
  | 'session'

/** 规则行为（后端 PermissionBehavior.ccLiteral） */
export type PermissionBehaviorLiteral = 'allow' | 'deny' | 'ask'

/** 权限模式（setMode 的 mode · 后端 ToolPermissionGate.modeToCcString） */
export type PermissionModeCcLiteral =
  | 'default' | 'plan' | 'acceptEdits' | 'bypassPermissions' | 'dontAsk' | 'auto'

/** 单条规则（ruleContent 缺省 = 整工具放行） */
export interface PermissionRuleValueWire {
  toolName: string
  ruleContent?: string
}

/** 规则型更新（addRules / replaceRules / removeRules 共用形状） */
export interface PermissionUpdateRulesWire {
  type: 'addRules' | 'replaceRules' | 'removeRules'
  rules: PermissionRuleValueWire[]
  behavior: PermissionBehaviorLiteral
  destination: PermissionUpdateDestination
}
/** 模式型更新 */
export interface PermissionUpdateSetModeWire {
  type: 'setMode'
  mode: PermissionModeCcLiteral
  destination: PermissionUpdateDestination
}

/** [plan-approval] 计划审批「退出并执行」请求（POST /sessions/{id}/plan/exit） */
export interface PlanExitRequest {
  /** 用户批准的计划正文（可含编辑） */
  plan: string
  /** 执行方式（CC 串） */
  mode: PermissionModeCcLiteral
  /** true = 新建会话在干净上下文执行；false/缺省 = 当前会话继续 */
  clearContext?: boolean
}

/** [plan-approval] 计划审批「退出并执行」响应 */
export interface PlanExitResponse {
  sessionId: string
  cleared: boolean
}
/** 目录型更新 */
export interface PermissionUpdateDirectoriesWire {
  type: 'addDirectories' | 'removeDirectories'
  directories: string[]
  destination: PermissionUpdateDestination
}
/** 权限更新（6 型判别联合 · 与后端线格式逐字段一致） */
export type PermissionUpdate =
  | PermissionUpdateRulesWire
  | PermissionUpdateSetModeWire
  | PermissionUpdateDirectoriesWire

// ---- 桌面控制授权载荷（computerUse）· 线格式 ----
//
// WHY 单独一份类型：审批气泡要在「允许/拒绝」之外展示**每个应用的授权范围**
// （只查看 / 可点击 / 完全操作）与**被请求的额外能力**（剪贴板读写等）。
// 授权语义一律由后端算好并给成**大白话文案**（tierLabel / flagLabels），
// 前端只渲染、不做「read/click/full → 中文」的映射（映射规则是后端的业务语义，
// 前端另写一份必然漂移）。
//
// ⚠️ `tier` 是机器值（read/click/full）：仅供调试/排障，**不得**直接展示给用户。

/** 桌面控制 · 单个应用条目 */
export interface ComputerUseApp {
  /** 应用标识（授权键） */
  appId: string
  /** 展示名 */
  displayName: string
  /** 授权范围机器值（read/click/full）· 仅排障用，不展示 */
  tier?: string
  /** 授权范围的大白话文案（后端给 · 原样渲染） */
  tierLabel?: string
  /** 本次会话此前已授权 */
  alreadyGranted?: boolean
  /** 目标应用未安装 */
  notInstalled?: boolean
}

/** 桌面控制授权载荷（一次请求 = 一整组应用 + 一组额外能力） */
export interface ComputerUseApproval {
  /** 被请求的应用清单 */
  apps?: ComputerUseApp[] | null
  /** 模型给用户看的一句话理由 */
  reason?: string | null
  /** 被请求的额外能力（**只含被请求的**；前端只渲染这些） */
  requestedFlags?: string[] | null
  /** 额外能力 → 大白话文案（后端给 · 原样渲染） */
  flagLabels?: Record<string, string> | null
}

export interface PermissionRequestEvent extends StreamEventBase {
  type: 'permission.request'
  requestId: string
  toolName: string
  toolInput?: unknown
  reason?: { type: string; detail: string } | null
  /** 危险命令警告（红/黄警示文案；空/缺省则正常弹窗） */
  warning?: string | null
  description?: string | null
  /** 一键授权建议（后端 PermissionPromptDetails.suggestions）· 原样回传 updatedPermissions */
  suggestions?: PermissionUpdate[] | null
  blockedPath?: string | null
  /** AskUser 问题（便捷访问；实际 wire 位置在 toolInput.questions，解析 toolInput 获得） */
  questions?: AskUserQuestion[]
  /** 桌面控制授权载荷 · null/缺省 ⇒ 不是桌面控制请求（走普通审批分支） */
  computerUse?: ComputerUseApproval | null
}
/** 压缩警告抑制态（对齐 CC compactWarningStore/TokenWarning · STOMP token_warning）
 *
 *  <p>[P3-d 口径统一 2026-09-11] <b>本事件的 tokenUsage/contextWindow/percentLeft 是「阈值相对」口径，
 *  不是上下文快照口径</b>：后端 wire 字段名仍是 {@code percentLeft}（JSON 键 = AgentEvent.TokenWarning
 *  的 record 分量名，未随改名变化；改名的是 {@code CompactThresholdSystem.TokenWarningState} 的
 *  <b>访问器</b> {@code thresholdRelativePercentLeft}）——但语义 = {@code max(0, round((threshold − usage)
 *  / threshold × 100))}，分母 threshold = autoCompactThreshold（≠ 上下文窗口）；tokenUsage 还是**本地
 *  估算**（非服务端真实 usage）。**禁止当「上下文剩余 %」渲染**，要数字请走快照口径
 *  （{@code resolveCtxInfo}）。 */
export interface TokenWarningEvent extends StreamEventBase {
  type: 'token_warning'
  /** 压缩警告抑制态：压缩成功=true → 前端清除该会话告警；false（抑制位复位）**不等于显示** ——
   *  是否显示另看载荷有无真实用量数字（{@code tokenUsage>0} 才显示；后端抑制开关翻转时推的
   *  占位载荷 tokenUsage=0/contextWindow=0/percentLeft=null 仍不显示）。 */
  suppressed?: boolean
  /** 当前 token 用量（**本地估算** · 阈值判定用，非服务端真实 usage） */
  tokenUsage?: number
  /** 有效上下文窗口（= 窗口 − reserved；阈值口径分母，非模型原始 max_context_tokens） */
  contextWindow?: number
  /** 阈值相对百分比（分母 = autoCompactThreshold · 内部四态判定用；**不是**剩余百分比，禁止展示） */
  percentLeft?: number
}

/** 压缩进度事件（STOMP /topic/sessions/{sid}/compact-progress · 后端 CompactProgressState.toFrontendJson）。
 *  hooks_start{hookType} 各压缩 hook 前；compact_start 摘要请求前（进度条起步）；
 *  compact_progress{chars} 摘要流式已收字符（Java 扩展，前端驱动进度条蠕动）；compact_end 摘要结束（含 finally）。 */
export interface CompactProgressEventType {
  type: 'hooks_start' | 'compact_start' | 'compact_end' | 'compact_progress'
  /** hooks_start 的 hook 阶段：pre_compact / post_compact / session_start */
  hookType?: 'pre_compact' | 'post_compact' | 'session_start'
  /** compact_progress：已流式收到的摘要字符数（单调增） */
  chars?: number
}

export interface ApiRetryEvent extends StreamEventBase {
  type: 'api_retry'
  subtype?: string
  attempt?: number
  maxRetries?: number
  retryDelayMs?: number
  errorStatus?: number | null
  error?: string | null
  uuid?: string | null
}
export type StreamEvent =
  | MessageChunkEvent | MessageCompleteEvent | MessageUsageEvent | MessageErrorEvent | MessageCancelledEvent
  | MessageToolCallEvent | MessageToolResultEvent
  | SessionStatusEvent | SessionTitleEvent | PermissionRequestEvent | ApiRetryEvent | TokenWarningEvent
  | QueueChangedEvent | QueueDrainedEvent
  | StreamEventBase

// ---- 排队命令出站事件（B5 · STOMP /topic/sessions/{sid}/queue）----
/** 排队命令单条（queue.changed 的 commands[] / queue.drained 的 commands[]） */
export interface QueueCommandItem {
  uuid?: string
  content?: string
  mode?: string
  priority?: string
  isMeta?: boolean
}
/** queue.changed：入队/出队/清空后推会话级排队快照 */
export interface QueueChangedEvent extends StreamEventBase {
  type: 'queue.changed'
  sessionId?: string | null
  commands?: QueueCommandItem[]
}
/** queue.drained：CronIdleExecutor 消费 busy-queued 后推（排队行移除 + 注册新 streamTopic） */
export interface QueueDrainedEvent extends StreamEventBase {
  type: 'queue.drained'
  sessionId?: string | null
  drained?: (QueueCommandItem & { streamTopic?: string })[]
  commands?: QueueCommandItem[]
}

// ---- STOMP /topic/tasks 后台任务事件（对齐后端 SdkEventQueue / LlmAgentLoop，载荷扁平 snake_case）----
/** /topic/tasks 订阅主题（后台任务 SDK 事件通道） */
export const TASKS_TOPIC = '/topic/tasks'

/** 后台任务事件 subtype（drain 事件运行时 type 恒为 'system'，subtype 区分；
 *  stop_hook_summary = [P2-15] Stop hook 摘要（元数据型 · 非任务）同通道出站） */
export type TaskEventSubtype =
  | 'task_started' | 'task_progress' | 'task_notification' | 'session_state_changed'
  | 'stop_hook_summary'
  | 'async_wake_summary'

/** 任务 usage 内部对象（对齐后端 SdkEventQueue.TaskUsage） */
export interface TaskEventUsage {
  total_tokens?: number
  tool_uses?: number
  duration_ms?: number
}

/** 任务事件统一基接口 · 载荷扁平：type/subtype/uuid/session_id 等 snake_case 字段平级（对齐 toFlatJsonNodes 展开） */
export interface TaskEventBase {
  type: 'system' | 'tool_use_summary'
  subtype?: TaskEventSubtype | null
  session_id?: string | null
  uuid?: string | null
}

/** 任务启动（对齐后端 TaskStartedEvent：type='system' + subtype='task_started'） */
export interface TaskStartedEvent extends TaskEventBase {
  type: 'system'
  subtype: 'task_started'
  task_id?: string | null
  tool_use_id?: string | null
  description?: string | null
  task_type?: string | null
  workflow_name?: string | null
  prompt?: string | null
}

/** 任务进度（对齐后端 TaskProgressEvent） */
export interface TaskProgressEvent extends TaskEventBase {
  type: 'system'
  subtype: 'task_progress'
  task_id?: string | null
  tool_use_id?: string | null
  description?: string | null
  usage?: TaskEventUsage | null
  last_tool_name?: string | null
  summary?: string | null
  workflow_progress?: unknown[] | null
}

/** 任务终态通知（对齐后端 TaskNotificationEvent；status='completed'|'failed'|'stopped'） */
export interface TaskNotificationEvent extends TaskEventBase {
  type: 'system'
  subtype: 'task_notification'
  task_id?: string | null
  tool_use_id?: string | null
  status?: string | null
  output_file?: string | null
  summary?: string | null
  usage?: TaskEventUsage | null
}

/**
 * 后端 d973edad 新增顶层 type='task.notification' 结构化事件（/topic/tasks · 后台任务每次终态
 * completed/failed/killed 都直推，含空闲路径）。wire 字段 = task_id（后端 TaskNotificationEvent
 * @JsonProperty("task_id")），且任务 id 同时落 StreamEvent 基类 userMessageId 槽位；sessionId 由
 * StreamEvent 承载。⚠️ 勿声明 taskId（camelCase）——wire 从不含该键，旧实现读 evt.taskId → 终态
 * addActivity 永不执行 → 子代理后台任务「运行中」虚高（2026-09-05 修复）。与既有
 * system+subtype=task_notification 并存 —— 前者是结构化载荷（前端按会话过滤 + 更新任务状态），
 * 后者是旧 type='system' 通知（其 task_id 已正确）。
 */
export interface TaskNotificationWireEvent {
  type: 'task.notification'
  sessionId?: string | null
  /** 任务 id（@JsonProperty("task_id")） */
  task_id?: string | null
  /** StreamEvent 基类槽位（后端把 taskId 同时放入 userMessageId 槽，作兜底） */
  userMessageId?: string | null
  status?: string | null
  summary?: string | null
}

/** 会话状态变更（对齐后端 SessionStateChangedEvent） */
export interface SessionStateChangedEvent extends TaskEventBase {
  type: 'system'
  subtype: 'session_state_changed'
  state?: string | null
}

/** 工具使用摘要（单对象，type='tool_use_summary'，对齐 LlmAgentLoop:6425-6434） */
export interface ToolUseSummaryEvent extends TaskEventBase {
  type: 'tool_use_summary'
  summary?: string | null
  preceding_tool_use_ids?: string[] | null
}

/**
 * [P2-15] Stop hook 摘要（单对象，type='system' + subtype='stop_hook_summary'）·
 * 对齐 CC {@code createStopHookSummaryMessage}（utils/messages.ts:4838-4866）经 stopHooks.ts:309-318
 * yield 进消息流。Java 出站点 {@code LlmAgentLoop.emitStopHookSummarySdkMessage} → /topic/tasks。
 *
 * <p><b>元数据型内容</b>（hook 计数 / 错误列表 / 阻止继续原因），<b>不是</b>对话正文 ——
 * 渲染必须走独立摘要行（对齐 CC SystemTextMessage.StopHookSummaryMessage），不得当普通气泡。
 *
 * <p>{@code hook_label}：CC 为 {@code string|undefined}；Stop/SubagentStop 生产形态为 null
 * （CC compact 摘要以外唯一生产者为 Pre/PostToolUse，本仓 Stop 摘要恒 null）。
 */
export interface StopHookSummaryEvent extends TaskEventBase {
  type: 'system'
  subtype: 'stop_hook_summary'
  hook_count?: number | null
  hook_infos?: string[] | null
  hook_errors?: string[] | null
  prevented_continuation?: boolean | null
  stop_reason?: string | null
  has_output?: boolean | null
  hook_label?: string | null
  total_duration_ms?: number | null
}

/**
 * asyncRewake exit 2 的用户侧摘要（CC {@code rewakeSummary}，缺省 "Stop hook feedback"）·
 * type='system' + subtype='async_wake_summary'，经 /topic/tasks；模型侧 system-reminder 另走
 * NotificationQueue。前端只做非阻塞 toast，不写会话正文。
 */
export interface AsyncWakeSummaryEvent extends TaskEventBase {
  type: 'system'
  subtype: 'async_wake_summary'
  hook_name?: string | null
  summary?: string | null
  command?: string | null
  exit_code?: number | null
  stdout?: string | null
  stderr?: string | null
  timestamp_ms?: number | null
}

/** /topic/tasks 载荷（drain 出站为 JSON 数组）单条事件联合 */
export type TaskEvent =
  | TaskStartedEvent
  | TaskProgressEvent
  | TaskNotificationEvent
  | SessionStateChangedEvent
  | ToolUseSummaryEvent
  | StopHookSummaryEvent
  | AsyncWakeSummaryEvent
  | TaskNotificationWireEvent

/** 子代理 transcript 单条消息（对齐后端 AgentMessage record · GET /sessions/{sid}/subagents/{agentId}/transcript） */
export interface AgentTranscriptMessage {
  role: 'user' | 'assistant' | 'system' | 'tool'
  content: string
  isApiError: boolean
  agentId: string | null
  isSidechain: boolean
  uuid: string | null
  parentUuid: string | null
  /** assistant 消息内 tool_use 块（id/name/arguments） */
  toolCalls?: { id: string; name: string; arguments: string }[] | null
  /** tool_result 消息的 tool_use id */
  toolCallId: string | null
  /** 思考内容（CC msg.reasoning · 子代理转录里原样保存，后端 2026-10-21 起透出） */
  reasoning?: string | null
  /** 转录节点写入时间（ISO-8601 带偏移 · 后端 AgentMessage.timestamp；无则 null）
   *  —— 复用到主对话渲染时喂 `createdAt`/`time`，才有「已完成 · 时长」与消息头时间。 */
  timestamp?: string | null
  /** 是否系统注入的 meta 行（技能清单 / 外部改文件 / hook 回执…）· 后端 2026-11-02 起透出。
   *  ⛔ 不传 = false：旧转录没有该字段，那些历史记录里的 meta 行仍会被当普通 user 消息
   *  （只影响历史只读，新写入的都有）。 */
  isMeta?: boolean
  /** 作者（'attachment' / 'system' / null）· 与主对话 ChatMessageDto.author 同义。 */
  author?: string | null
  /** 注入 subtype（skill_listing / edited_text_file / …）· 用于摘要文案。 */
  subtype?: string | null
  /** [agent-notice] SendMessage 协作通知行的 UI 摘要（后端 AgentMessage.summary） */
  summary?: string | null
}

/**
 * Hook 命令载荷 · 对齐后端 {@code HookCommand} sealed interface
 * （Jackson {@code @JsonTypeInfo} 按 type 字段多态：command/prompt/http/agent/mcp_tool）。
 * 仅取 UI 展示所需字段（type/statusMessage/once + 各子类型的命令串）。
 */
export interface HookCommandConfig {
  /** CC 字面量：command / prompt / http / agent / mcp_tool */
  type: 'command' | 'prompt' | 'http' | 'agent' | 'mcp_tool'
  /** 自定义状态文案（getHookDisplayText 优先用其做展示） */
  statusMessage?: string | null
  /** true = 执行一次后移除 */
  once?: boolean | null
  /** CommandHook.command */
  command?: string | null
  /** PromptHook.prompt / AgentHook.prompt */
  prompt?: string | null
  /** HttpHook.url */
  url?: string | null
  /** McpToolHook.server */
  server?: string | null
  /** McpToolHook.tool */
  tool?: string | null
}

/**
 * 单个 hook 配置 · 对齐后端 {@code IndividualHookConfig} record（五字段：
 * event/config/matcher/source/pluginName，hooksSettings.ts:22-28）。
 */
export interface HookItem {
  /** HookEventType 枚举名（如 "SESSION_START"） */
  event: string
  config: HookCommandConfig
  /** 匹配器字符串（如工具名 "Write"），无匹配器为 null */
  matcher?: string | null
  /** HookSource 枚举名（如 "USER_SETTINGS"） */
  source?: string | null
  /** 插件名（仅 PLUGIN_HOOK 来源有） */
  pluginName?: string | null
}

// ---- Branch / Export / Doctor（Phase 5 · 业务面板 · 对齐 nexusai-backend 各 Controller）----

/** GET /api/v1/branches 列表项（BranchController.list · git worktree list --porcelain 解析） */
export interface BranchWorktree {
  /** worktree 绝对路径 */
  path: string
  /** HEAD 提交 hash */
  head: string | null
  /** 分支名（refs/heads 简名；detached HEAD 时为 null） */
  branch: string | null
  /** detached HEAD 标记（porcelain 输出含 detached 时存在） */
  detached?: boolean
}

/** POST /api/v1/branches 创建/恢复分支响应（BranchController.create · status: created|resumed） */
export interface BranchCreateResponse {
  slug: string
  status: 'created' | 'resumed' | 'error' | 'fail'
  branch?: string | null
  path?: string | null
  gitRoot?: string | null
  error?: string | null
}

/** POST /{slug}/keep 与 DELETE /{slug} 响应（BranchController.keep/remove） */
export interface BranchActionResponse {
  slug: string
  status: 'kept' | 'removed' | 'error' | 'fail'
  discardChanges?: boolean
  error?: string | null
}

/** POST /api/v1/export/{sessionId}/copy 响应（ExportController.copy · 返回 markdown 字符数与消息数） */
export interface ExportCopyResponse {
  sessionId: string
  action: 'copied'
  chars: number
  messages: number
}

/** POST /api/v1/export/{sessionId}/share 响应（ExportController.share · expiresIn 固定 7d） */
export interface ExportShareResponse {
  sessionId: string
  shareUrl: string
  expiresIn: string
}

/** Doctor 单项检查（DoctorController.checks[i] · status: pass|fail|warn） */
export type DoctorCheckStatus = 'pass' | 'fail' | 'warn'
export interface DoctorCheck {
  name: string
  status: DoctorCheckStatus
  detail: Record<string, unknown>
}

/** GET /api/v1/doctor 诊断报告（DoctorController.diagnose · status: ok|degraded） */
export interface DoctorReport {
  status: 'ok' | 'degraded'
  checks: DoctorCheck[]
  warnings: string[]
}

// ---- 附件面（FE-11/F27/CHK-8 · 对齐后端 AttachmentMessageDto）----
/** 消息附件（type='attachment' 项；attachment.type 区分子类型：tombstone/hook_stopped_continuation/output_token_usage/background_task_notification 等） */
export interface AttachmentMessageDto {
  /** 附件承载消息 id（tombstone 时为 targetMessageId 来源）；后端部分附件 id=null */
  id?: string | null
  /** 消息角色名：'attachment' */
  type?: string | null
  /** 附件子类型（tombstone / hook_stopped_continuation / output_token_usage / background_task_notification …） */
  attachmentType?: string | null
  /** 附件内容（文本/XML/JSON 串，按 attachmentType 解析） */
  content?: string | null
  /** 工具使用 id（部分附件关联） */
  toolUseId?: string | null
  /** tombstone：要移除/标记的目标消息 id（F27） */
  targetMessageId?: string | null
  /** output_token_usage：本轮 token 用量（F37/CHK-8） */
  outputTokenTurn?: number | null
  /** output_token_usage：本会话累计 token 用量 */
  outputTokenSession?: number | null
  /** output_token_usage：预算上限 */
  outputTokenBudget?: number | null
}

// ---- 压缩进度事件（§2 / CMP-5 · 对齐 CC Tool.ts:150-156 + 后端 CompactProgressEvent sealed interface）----
/** 压缩 5 事件之一：hooks_start（hookType=pre_compact/session_start/post_compact） */
export interface CompactHooksStartEvent extends StreamEventBase {
  type: 'hooks_start'
  hookType?: 'pre_compact' | 'session_start' | 'post_compact' | string | null
}
/** 压缩开始 */
export interface CompactStartEvent extends StreamEventBase {
  type: 'compact_start'
}
/** 压缩结束（无论成败） */
export interface CompactEndEvent extends StreamEventBase {
  type: 'compact_end'
}
export type CompactProgressEvent = CompactHooksStartEvent | CompactStartEvent | CompactEndEvent

// ---- turn 时长 / 预算（F34 · 对齐 CC messages.ts:4433-4448）----
export interface TurnDurationEvent extends StreamEventBase {
  type: 'turn_duration'
  subtype?: 'turn_duration'
  durationMs?: number | null
  budgetTokens?: number | null
  budgetLimit?: number | null
  budgetNudges?: number | null
  messageCount?: number | null
}

// ---- tombstone（F27 · 对齐 CC query.ts:713-717）----
export interface MessageTombstoneEvent extends StreamEventBase {
  type: 'message.tombstone'
  targetMessageId: string
}

// ---- MCP 连接状态（FM-3 · 对齐 CC useMcpConnectivityStatus.tsx，后端未出站先备类型）----
export interface McpConnectivityEvent extends StreamEventBase {
  type: 'mcp.connectivity'
  server?: string | null
  status?: 'connected' | 'needs-auth' | 'failed' | string | null
  authUrl?: string | null
  authSuccess?: boolean | null
}

// ---- hook 进度消息流（FE-08 · 对齐 CC types/hooks.ts:234-241，后端未出站先备类型）----
export interface HookProgress extends StreamEventBase {
  type: 'hook_progress'
  hookEvent?: string | null
  hookName?: string | null
  command?: string | null
  promptText?: string | null
  statusMessage?: string | null
  toolUseId?: string | null
  parentToolUseId?: string | null
}

// ---- 工具元数据（§11.6 ToolMeta · 对齐 CC MCPToolListView.tsx，后端未出站先备类型）----
export interface ToolMeta {
  name: string
  type?: string | null
  server?: string | null
  userFacingName?: string | null
  isDestructive?: boolean | null
  isReadOnly?: boolean | null
  isOpenWorld?: boolean | null
  isResultTruncated?: boolean | null
}

// ---- 预测性输入建议（FE-07 · 对齐 CC usePromptSuggestion，后端未出站先备类型）----
export interface PromptSuggestion {
  suggestion: string
  promptId?: string | null
  generationRequestId?: string | null
}

// ---- [V329] 会话「无人值守 / Brief」状态（GET /sessions/{id}/mode）----
export interface SessionModeDto {
  sessionId: string
  /** 本会话显式开启无人值守（sessions.unattended_mode） */
  unattended: boolean
  /** 本会话 Brief 开启（sessions.brief_mode；SendUserMessage 可用） */
  brief: boolean
  /** 已接入的 IM 渠道实例数（无人值守唯一硬前置） */
  channels: number
  canEnableUnattended: boolean
}

/** [V329] 模式开关请求体（PUT /sessions/{id}/mode/{unattended|brief}） */
export interface SessionModeToggleRequest {
  enabled: boolean
  /** [Q8] 关 Brief 且无人值守开启时：true = 用户已确认同时退出无人值守（一次请求原子生效） */
  cascadeExitUnattended?: boolean
}

// ---- AST 结构化工具（AstGrep/AstEdit）· 工具 UI 载荷 ----
/** AstGrep 单条匹配（行列 1 基；text 超过 200 字符被后端截断加 `…`）。 */
export interface AstGrepMatchDto {
  line: number
  column: number
  endLine: number
  endColumn: number
  text: string
  meta: Record<string, string>
}

export interface AstGrepFileDto {
  path: string
  language: string
  matches: AstGrepMatchDto[]
}

/** AstGrep 工具结果的结构化载荷（kind 固定 'ast_grep'）。 */
export interface AstGrepPayload {
  kind: 'ast_grep'
  pattern: string
  lang: string | null
  scope: string
  filesSearched: number
  skip: number
  limitReached: boolean
  truncated: boolean
  totalMatches: number
  more: number
  files: AstGrepFileDto[]
}

/** AstEdit 单条变更（before/after 均可能被后端截断）。 */
export interface AstEditChangeDto {
  line: number
  column: number
  endLine: number
  endColumn: number
  before: string
  after: string
}

export interface AstEditFileDto {
  path: string
  changes: AstEditChangeDto[]
}

/** AstEdit 工具结果的结构化载荷（kind 固定 'ast_edit'）。 */
export interface AstEditPayload {
  kind: 'ast_edit'
  applied: boolean
  ops: Array<{ pat: string; out: string }>
  paths: string[]
  totalReplacements: number
  filesTouched: number
  limitReached: boolean
  truncated: boolean
  more: number
  files: AstEditFileDto[]
}

/** 旁问（/btw）请求体 · POST /api/v1/sessions/{id}/btw */
export interface SideQuestionRequest {
  question: string
  /** 可选客户端请求 ID（用于 POST /btw/cancel 精确中止本次旁问） */
  requestId?: string
}

/** 本次旁问调用的 token 用量（不计入主会话累计账本） */
export interface SideQuestionUsageDto {
  inputTokens: number
  outputTokens: number
  cacheReadInputTokens: number
  cacheCreationInputTokens: number
}

/** 旁问（/btw）响应体 · POST /api/v1/sessions/{id}/btw */
export interface SideQuestionResponse {
  answer: string
  usage?: SideQuestionUsageDto | null
}
