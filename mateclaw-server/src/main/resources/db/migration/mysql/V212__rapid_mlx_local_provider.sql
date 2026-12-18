-- V212: register Rapid-MLX as a local OpenAI-compatible provider.
-- See the H2 copy for full background.

INSERT INTO mate_model_provider (provider_id, name, api_key_prefix, chat_model, api_key, base_url, generate_kwargs, is_custom, is_local, support_model_discovery, support_connection_check, freeze_url, require_api_key, create_time, update_time)
VALUES (
  'rapid-mlx',
  'Rapid-MLX (Local, Apple Silicon)',
  '',
  'OpenAIChatModel',
  '',
  'http://127.0.0.1:8000/v1',
  '{}',
  FALSE, TRUE, TRUE, TRUE, FALSE, FALSE,
  NOW(), NOW()
)
ON DUPLICATE KEY UPDATE
  name = VALUES(name),
  update_time = VALUES(update_time);
