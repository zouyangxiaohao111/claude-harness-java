-- [external-agent 2026-11-27] 每个外部 CLI 运行时单独的出站代理（走 Google 的 agy 必需）。
-- 语义三态（与 settings.http_proxy 一致）：
--   NULL  = 未配置 ⇒ 回落全局 settings.http_proxy → 进程环境变量 → 直连
--   ''    = 显式直连（压过全局，不再回落）
--   非空  = 该 runtime 用这个代理（如 http://127.0.0.1:7897）
-- ⛔ 与 base_url 不是一回事：base_url 覆盖 CLI 的 API 接口地址，proxy 是 HTTP 出站代理。
ALTER TABLE cli_runtime_config ADD COLUMN proxy TEXT;