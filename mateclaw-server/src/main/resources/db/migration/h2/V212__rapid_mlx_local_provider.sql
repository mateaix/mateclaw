-- V212: register Rapid-MLX as a local OpenAI-compatible provider.
--
-- Rapid-MLX serves MLX models on Apple Silicon behind an OpenAI-compatible
-- API (default http://127.0.0.1:8000/v1, started with
-- `rapid-mlx serve <model> --port 8000`). No API key is needed unless the
-- server was started with one. GET /v1/models lists the loaded models, so
-- model discovery and the connection check both work. Like the other local
-- providers it stays disabled (V55) until the user turns it on.

MERGE INTO mate_model_provider (provider_id, name, api_key_prefix, chat_model, api_key, base_url, generate_kwargs, is_custom, is_local, support_model_discovery, support_connection_check, freeze_url, require_api_key, create_time, update_time)
KEY (provider_id)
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
);
