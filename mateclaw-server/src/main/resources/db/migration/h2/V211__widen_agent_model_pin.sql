-- A qualified pin includes a provider (64), a model ID (128), and two delimiters.
ALTER TABLE mate_agent ALTER COLUMN model_name SET DATA TYPE VARCHAR(256);
