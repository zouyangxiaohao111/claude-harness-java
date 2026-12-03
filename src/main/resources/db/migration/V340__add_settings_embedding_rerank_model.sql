-- [V340 模型档位 · 向量/重排] settings 单例行新增两个档位列：
--   embedding_model_name / rerank_model_name（TEXT，可空；存全名 providerName/modelName 或裸名）。
--
-- 语义：
--   * NULL = 未配置 ⇒ 知识库检索模型解析退回 kb_config 显式值 → autoPick（同类型首个启用模型）；
--   * 非空 = 模型档位页「向量模型 / 重排模型」两档的绑定（[V340] ModelTierRole.EMBEDDING/RERANK）；
--   * ⛔ 与 kb_* 域不同：kb_* 八列已于 V273 全部迁出到 kb_config（那份裁定不回退），
--     本表只承载「UI 档位绑定」这一层，读取顺序 = 档位 → kb_config → autoPick。
ALTER TABLE settings ADD COLUMN embedding_model_name TEXT;
ALTER TABLE settings ADD COLUMN rerank_model_name TEXT;
