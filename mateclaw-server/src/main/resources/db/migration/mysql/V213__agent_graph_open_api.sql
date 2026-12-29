ALTER TABLE mate_agent_graph ADD COLUMN api_enabled BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE mate_agent_graph_api_key ADD COLUMN enabled BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE mate_agent_graph_api_key ADD COLUMN requests_per_minute INTEGER NOT NULL DEFAULT 60;
ALTER TABLE mate_agent_graph_api_key ADD COLUMN window_minute BIGINT NOT NULL DEFAULT 0;
ALTER TABLE mate_agent_graph_api_key ADD COLUMN window_count INTEGER NOT NULL DEFAULT 0;

CREATE TABLE mate_agent_graph_api_call (
    id BIGINT NOT NULL PRIMARY KEY,
    workspace_id BIGINT NOT NULL,
    api_key_id BIGINT NOT NULL,
    operation VARCHAR(32) NOT NULL,
    http_status INTEGER NOT NULL,
    create_time DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    FOREIGN KEY (workspace_id, api_key_id) REFERENCES mate_agent_graph_api_key (workspace_id, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
CREATE INDEX ix_ag_calls ON mate_agent_graph_api_call (workspace_id, api_key_id, create_time);
