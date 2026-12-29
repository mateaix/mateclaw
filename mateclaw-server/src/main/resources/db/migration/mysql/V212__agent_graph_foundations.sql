-- AgentGraph owns these tables. Composite references keep every child in its parent's workspace.
-- Draft previews have no published revision and cannot attach to a conversation.

CREATE TABLE mate_agent_graph (
    id BIGINT NOT NULL PRIMARY KEY,
    workspace_id BIGINT NOT NULL,
    name VARCHAR(160) NOT NULL,
    description LONGTEXT,
    draft_json LONGTEXT,
    latest_revision_id BIGINT,
    enabled BOOLEAN NOT NULL DEFAULT FALSE,
    archived BOOLEAN NOT NULL DEFAULT FALSE,
    deleted INTEGER NOT NULL DEFAULT 0,
    created_by BIGINT NOT NULL,
    create_time DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    update_time DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    UNIQUE (workspace_id, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
CREATE INDEX ix_ag_graph_list ON mate_agent_graph (workspace_id, deleted, archived, update_time);

CREATE TABLE mate_agent_graph_revision (
    id BIGINT NOT NULL PRIMARY KEY,
    workspace_id BIGINT NOT NULL,
    graph_id BIGINT NOT NULL,
    revision INTEGER NOT NULL,
    definition_json LONGTEXT NOT NULL,
    note_text VARCHAR(512),
    created_by BIGINT NOT NULL,
    create_time DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    update_time DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    UNIQUE (workspace_id, graph_id, id),
    UNIQUE (workspace_id, graph_id, revision),
    CHECK (revision > 0),
    FOREIGN KEY (workspace_id, graph_id) REFERENCES mate_agent_graph (workspace_id, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE mate_agent_graph_conversation (
    id BIGINT NOT NULL PRIMARY KEY,
    workspace_id BIGINT NOT NULL,
    graph_id BIGINT NOT NULL,
    revision_id BIGINT NOT NULL,
    subject_key VARCHAR(160) NOT NULL,
    title VARCHAR(256),
    variables_json LONGTEXT,
    current_run_id BIGINT,
    status VARCHAR(32) NOT NULL,
    pinned BOOLEAN NOT NULL DEFAULT FALSE,
    archived BOOLEAN NOT NULL DEFAULT FALSE,
    deleted INTEGER NOT NULL DEFAULT 0,
    created_by BIGINT NOT NULL,
    create_time DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    update_time DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    UNIQUE (workspace_id, graph_id, revision_id, subject_key, id),
    FOREIGN KEY (workspace_id, graph_id, revision_id) REFERENCES mate_agent_graph_revision (workspace_id, graph_id, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
CREATE INDEX ix_ag_conversations ON mate_agent_graph_conversation (workspace_id, subject_key, deleted, archived, update_time);

CREATE TABLE mate_agent_graph_run (
    id BIGINT NOT NULL PRIMARY KEY,
    workspace_id BIGINT NOT NULL,
    graph_id BIGINT NOT NULL,
    revision_id BIGINT,
    subject_key VARCHAR(160) NOT NULL,
    conversation_id BIGINT,
    source_type VARCHAR(24) NOT NULL,
    request_id VARCHAR(128),
    request_hash VARCHAR(64),
    input_json LONGTEXT,
    output_json LONGTEXT,
    status VARCHAR(32) NOT NULL,
    error_message LONGTEXT,
    started_at DATETIME(6),
    completed_at DATETIME(6),
    elapsed_ms BIGINT,
    created_by BIGINT NOT NULL,
    create_time DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    update_time DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    UNIQUE (workspace_id, id),
    UNIQUE (workspace_id, conversation_id, id),
    UNIQUE (workspace_id, graph_id, subject_key, request_id),
    CHECK (revision_id IS NOT NULL OR (source_type = 'PREVIEW' AND conversation_id IS NULL)),
    FOREIGN KEY (workspace_id, graph_id) REFERENCES mate_agent_graph (workspace_id, id),
    FOREIGN KEY (workspace_id, graph_id, revision_id) REFERENCES mate_agent_graph_revision (workspace_id, graph_id, id),
    FOREIGN KEY (workspace_id, graph_id, revision_id, subject_key, conversation_id) REFERENCES mate_agent_graph_conversation (workspace_id, graph_id, revision_id, subject_key, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
CREATE INDEX ix_ag_runs ON mate_agent_graph_run (workspace_id, graph_id, status, create_time);
CREATE INDEX ix_ag_run_history ON mate_agent_graph_run (workspace_id, graph_id, create_time);

CREATE TABLE mate_agent_graph_turn (
    id BIGINT NOT NULL PRIMARY KEY,
    workspace_id BIGINT NOT NULL,
    conversation_id BIGINT NOT NULL,
    run_id BIGINT NOT NULL,
    turn_number INTEGER NOT NULL,
    question LONGTEXT NOT NULL,
    answer LONGTEXT,
    intermediate_json LONGTEXT,
    status VARCHAR(32) NOT NULL,
    created_by BIGINT NOT NULL,
    create_time DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    update_time DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    UNIQUE (workspace_id, conversation_id, turn_number),
    UNIQUE (workspace_id, run_id),
    CHECK (turn_number > 0),
    FOREIGN KEY (workspace_id, conversation_id, run_id) REFERENCES mate_agent_graph_run (workspace_id, conversation_id, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE mate_agent_graph_run_step (
    id BIGINT NOT NULL PRIMARY KEY,
    workspace_id BIGINT NOT NULL,
    run_id BIGINT NOT NULL,
    node_path VARCHAR(512) NOT NULL,
    iteration_index INTEGER NOT NULL DEFAULT 0,
    branch_name VARCHAR(128),
    input_json LONGTEXT,
    output_json LONGTEXT,
    changes_json LONGTEXT,
    status VARCHAR(32) NOT NULL,
    elapsed_ms BIGINT,
    created_by BIGINT NOT NULL,
    create_time DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    update_time DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    UNIQUE (workspace_id, run_id, id),
    FOREIGN KEY (workspace_id, run_id) REFERENCES mate_agent_graph_run (workspace_id, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
CREATE INDEX ix_ag_steps ON mate_agent_graph_run_step (workspace_id, run_id, create_time);

CREATE TABLE mate_agent_graph_checkpoint (
    id BIGINT NOT NULL PRIMARY KEY,
    workspace_id BIGINT NOT NULL,
    run_id BIGINT NOT NULL,
    step_id BIGINT NOT NULL,
    waiting_node VARCHAR(512) NOT NULL,
    context_json LONGTEXT NOT NULL,
    completed_steps_json LONGTEXT NOT NULL,
    variables_json LONGTEXT NOT NULL,
    resume_version INTEGER NOT NULL,
    status VARCHAR(32) NOT NULL,
    resumed_at DATETIME(6),
    created_by BIGINT NOT NULL,
    create_time DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    update_time DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    UNIQUE (workspace_id, run_id, resume_version),
    FOREIGN KEY (workspace_id, run_id, step_id) REFERENCES mate_agent_graph_run_step (workspace_id, run_id, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
CREATE INDEX ix_ag_waiting ON mate_agent_graph_checkpoint (workspace_id, status, update_time);

CREATE TABLE mate_agent_graph_environment (
    id BIGINT NOT NULL PRIMARY KEY,
    workspace_id BIGINT NOT NULL,
    name VARCHAR(128) NOT NULL,
    value_type VARCHAR(24) NOT NULL,
    sensitive_flag BOOLEAN NOT NULL DEFAULT FALSE,
    plain_value LONGTEXT,
    encrypted_value LONGTEXT,
    created_by BIGINT NOT NULL,
    create_time DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    update_time DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    UNIQUE (workspace_id, name),
    CHECK ((sensitive_flag = FALSE AND encrypted_value IS NULL) OR (sensitive_flag = TRUE AND plain_value IS NULL AND encrypted_value IS NOT NULL AND encrypted_value LIKE 'enc:v1:%'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE mate_agent_graph_api_key (
    id BIGINT NOT NULL PRIMARY KEY,
    workspace_id BIGINT NOT NULL,
    name VARCHAR(128) NOT NULL,
    key_hash VARCHAR(64) NOT NULL,
    scopes VARCHAR(512) NOT NULL,
    expires_at DATETIME(6),
    revoked_at DATETIME(6),
    last_used_at DATETIME(6),
    created_by BIGINT NOT NULL,
    create_time DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    update_time DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    UNIQUE (workspace_id, id),
    UNIQUE (key_hash),
    CHECK (CHAR_LENGTH(key_hash) = 64)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
CREATE INDEX ix_ag_keys ON mate_agent_graph_api_key (workspace_id, revoked_at);

CREATE TABLE mate_agent_graph_api_binding (
    id BIGINT NOT NULL PRIMARY KEY,
    workspace_id BIGINT NOT NULL,
    api_key_id BIGINT NOT NULL,
    graph_id BIGINT NOT NULL,
    scopes VARCHAR(512) NOT NULL,
    created_by BIGINT NOT NULL,
    create_time DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    update_time DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    UNIQUE (workspace_id, api_key_id, graph_id),
    FOREIGN KEY (workspace_id, api_key_id) REFERENCES mate_agent_graph_api_key (workspace_id, id),
    FOREIGN KEY (workspace_id, graph_id) REFERENCES mate_agent_graph (workspace_id, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
CREATE INDEX ix_ag_bindings ON mate_agent_graph_api_binding (workspace_id, graph_id);

-- Resolve the two optional back-references after creating their targets.
ALTER TABLE mate_agent_graph ADD CONSTRAINT fk_ag_latest_revision
    FOREIGN KEY (workspace_id, id, latest_revision_id)
    REFERENCES mate_agent_graph_revision (workspace_id, graph_id, id);
ALTER TABLE mate_agent_graph_conversation ADD CONSTRAINT fk_ag_current_run
    FOREIGN KEY (workspace_id, id, current_run_id)
    REFERENCES mate_agent_graph_run (workspace_id, conversation_id, id);
