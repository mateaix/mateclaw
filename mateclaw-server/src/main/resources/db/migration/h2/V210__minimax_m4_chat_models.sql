-- Keep existing regional model registrations and their user settings.
INSERT INTO mate_model_config (
    id, name, provider, model_name, max_tokens, max_input_tokens, modalities,
    builtin, enabled, is_default, create_time, update_time, deleted
)
SELECT models.id, models.model_name, models.provider, models.model_name,
       4096, 1000000, '["vision","video"]', TRUE, TRUE, FALSE, NOW(), NOW(), 0
FROM (
    SELECT 1000000909 AS id, 'minimax' AS provider, 'MiniMax-M4' AS model_name
    UNION ALL SELECT 1000000910, 'minimax-cn', 'MiniMax-M4'
) models
WHERE NOT EXISTS (
    SELECT 1 FROM mate_model_config existing
    WHERE existing.provider = models.provider AND existing.model_name = models.model_name
);
