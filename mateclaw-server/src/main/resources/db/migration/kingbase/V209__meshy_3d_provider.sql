-- V209: Register the Meshy 3D-generation provider and its models. See h2/V209 for full rationale.

INSERT INTO mate_model_provider (
    provider_id, name, api_key_prefix, chat_model, api_key, base_url,
    generate_kwargs, is_custom, is_local, support_model_discovery,
    support_connection_check, freeze_url, require_api_key, auth_type,
    create_time, update_time
)
SELECT 'meshy', 'Meshy', 'msy_', 'NotApplicable', '',
       'https://api.meshy.ai', '{}',
       FALSE, FALSE, FALSE, FALSE, FALSE, TRUE, 'api_key',
       NOW(), NOW()
FROM (SELECT 1 AS marker) seed
WHERE NOT EXISTS (
    SELECT 1 FROM mate_model_provider existing WHERE existing.provider_id = 'meshy'
);

INSERT INTO mate_model_config (
    id, name, provider, model_name, description,
    temperature, max_tokens, top_p, builtin, enabled, is_default,
    model_type, create_time, update_time, deleted
)
SELECT models.id, models.name, 'meshy', models.model_name, models.description,
       NULL, NULL, NULL, TRUE, TRUE, FALSE,
       'model3d', NOW(), NOW(), 0
FROM (
    SELECT 1000000540 AS id, 'Meshy 7.1' AS name, 'meshy-7.1' AS model_name,
           'Meshy 7.1 — 最高精度，支持文生 3D / 图生 3D / 多视角与 PBR 材质' AS description
    UNION ALL SELECT 1000000541, 'Meshy 6', 'meshy-6',
           'Meshy 6 — 上一代高精度模型'
    UNION ALL SELECT 1000000542, 'Meshy 6 Lite', 'meshy-6-lite',
           'Meshy 6 Lite — 速度最快、积分消耗最低，默认重拓扑为低面数网格'
) models
WHERE NOT EXISTS (
    SELECT 1 FROM mate_model_config existing
    WHERE existing.id = models.id
       OR (existing.provider = 'meshy' AND existing.model_name = models.model_name)
);
