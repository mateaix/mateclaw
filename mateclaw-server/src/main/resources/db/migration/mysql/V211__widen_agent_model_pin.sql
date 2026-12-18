-- A qualified pin includes a provider (64), a model ID (128), and two delimiters.
ALTER TABLE mate_agent MODIFY COLUMN model_name VARCHAR(256);
