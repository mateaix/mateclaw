-- AgentGraph owns these tables. Composite references keep every child in its parent's workspace.
-- Draft previews have no published revision and cannot attach to a conversation.

CREATE TABLE mate_agent_graph (
    id BIGINT NOT NULL PRIMARY KEY,
    workspace_id BIGINT NOT NULL,
    name VARCHAR(160) NOT NULL,
    description CLOB,
    draft_json CLOB,
    latest_revision_id BIGINT,
    enabled BOOLEAN NOT NULL DEFAULT FALSE,
    archived BOOLEAN NOT NULL DEFAULT FALSE,
    deleted INTEGER NOT NULL DEFAULT 0,
    created_by BIGINT NOT NULL,
    create_time TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    update_time TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE (workspace_id, id)
);
CREATE INDEX ix_ag_graph_list ON mate_agent_graph (workspace_id, deleted, archived, update_time);

CREATE TABLE mate_agent_graph_revision (
    id BIGINT NOT NULL PRIMARY KEY,
    workspace_id BIGINT NOT NULL,
    graph_id BIGINT NOT NULL,
    revision INTEGER NOT NULL,
    definition_json CLOB NOT NULL,
    note_text VARCHAR(512),
    created_by BIGINT NOT NULL,
    create_time TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    update_time TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE (workspace_id, graph_id, id),
    UNIQUE (workspace_id, graph_id, revision),
    CHECK (revision > 0),
    FOREIGN KEY (workspace_id, graph_id) REFERENCES mate_agent_graph (workspace_id, id)
);

CREATE TABLE mate_agent_graph_conversation (
    id BIGINT NOT NULL PRIMARY KEY,
    workspace_id BIGINT NOT NULL,
    graph_id BIGINT NOT NULL,
    revision_id BIGINT NOT NULL,
    subject_key VARCHAR(160) NOT NULL,
    title VARCHAR(256),
    variables_json CLOB,
    current_run_id BIGINT,
    status VARCHAR(32) NOT NULL,
    pinned BOOLEAN NOT NULL DEFAULT FALSE,
    archived BOOLEAN NOT NULL DEFAULT FALSE,
    deleted INTEGER NOT NULL DEFAULT 0,
    created_by BIGINT NOT NULL,
    create_time TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    update_time TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE (workspace_id, graph_id, revision_id, subject_key, id),
    FOREIGN KEY (workspace_id, graph_id, revision_id) REFERENCES mate_agent_graph_revision (workspace_id, graph_id, id)
);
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
    input_json CLOB,
    output_json CLOB,
    status VARCHAR(32) NOT NULL,
    error_message CLOB,
    started_at TIMESTAMP,
    completed_at TIMESTAMP,
    elapsed_ms BIGINT,
    created_by BIGINT NOT NULL,
    create_time TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    update_time TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE (workspace_id, id),
    UNIQUE (workspace_id, conversation_id, id),
    UNIQUE (workspace_id, graph_id, subject_key, request_id),
    CHECK (revision_id IS NOT NULL OR (source_type = 'PREVIEW' AND conversation_id IS NULL)),
    FOREIGN KEY (workspace_id, graph_id) REFERENCES mate_agent_graph (workspace_id, id),
    FOREIGN KEY (workspace_id, graph_id, revision_id) REFERENCES mate_agent_graph_revision (workspace_id, graph_id, id),
    FOREIGN KEY (workspace_id, graph_id, revision_id, subject_key, conversation_id) REFERENCES mate_agent_graph_conversation (workspace_id, graph_id, revision_id, subject_key, id)
);
CREATE INDEX ix_ag_runs ON mate_agent_graph_run (workspace_id, graph_id, status, create_time);
CREATE INDEX ix_ag_run_history ON mate_agent_graph_run (workspace_id, graph_id, create_time);

CREATE TABLE mate_agent_graph_turn (
    id BIGINT NOT NULL PRIMARY KEY,
    workspace_id BIGINT NOT NULL,
    conversation_id BIGINT NOT NULL,
    run_id BIGINT NOT NULL,
    turn_number INTEGER NOT NULL,
    question CLOB NOT NULL,
    answer CLOB,
    intermediate_json CLOB,
    status VARCHAR(32) NOT NULL,
    created_by BIGINT NOT NULL,
    create_time TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    update_time TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE (workspace_id, conversation_id, turn_number),
    UNIQUE (workspace_id, run_id),
    CHECK (turn_number > 0),
    FOREIGN KEY (workspace_id, conversation_id, run_id) REFERENCES mate_agent_graph_run (workspace_id, conversation_id, id)
);

CREATE TABLE mate_agent_graph_run_step (
    id BIGINT NOT NULL PRIMARY KEY,
    workspace_id BIGINT NOT NULL,
    run_id BIGINT NOT NULL,
    node_path VARCHAR(512) NOT NULL,
    iteration_index INTEGER NOT NULL DEFAULT 0,
    branch_name VARCHAR(128),
    input_json CLOB,
    output_json CLOB,
    changes_json CLOB,
    status VARCHAR(32) NOT NULL,
    elapsed_ms BIGINT,
    created_by BIGINT NOT NULL,
    create_time TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    update_time TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE (workspace_id, run_id, id),
    FOREIGN KEY (workspace_id, run_id) REFERENCES mate_agent_graph_run (workspace_id, id)
);
CREATE INDEX ix_ag_steps ON mate_agent_graph_run_step (workspace_id, run_id, create_time);

CREATE TABLE mate_agent_graph_checkpoint (
    id BIGINT NOT NULL PRIMARY KEY,
    workspace_id BIGINT NOT NULL,
    run_id BIGINT NOT NULL,
    step_id BIGINT NOT NULL,
    waiting_node VARCHAR(512) NOT NULL,
    context_json CLOB NOT NULL,
    completed_steps_json CLOB NOT NULL,
    variables_json CLOB NOT NULL,
    resume_version INTEGER NOT NULL,
    status VARCHAR(32) NOT NULL,
    resumed_at TIMESTAMP,
    created_by BIGINT NOT NULL,
    create_time TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    update_time TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE (workspace_id, run_id, resume_version),
    FOREIGN KEY (workspace_id, run_id, step_id) REFERENCES mate_agent_graph_run_step (workspace_id, run_id, id)
);
CREATE INDEX ix_ag_waiting ON mate_agent_graph_checkpoint (workspace_id, status, update_time);

CREATE TABLE mate_agent_graph_environment (
    id BIGINT NOT NULL PRIMARY KEY,
    workspace_id BIGINT NOT NULL,
    name VARCHAR(128) NOT NULL,
    value_type VARCHAR(24) NOT NULL,
    sensitive_flag BOOLEAN NOT NULL DEFAULT FALSE,
    plain_value CLOB,
    encrypted_value CLOB,
    created_by BIGINT NOT NULL,
    create_time TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    update_time TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE (workspace_id, name),
    CHECK ((sensitive_flag = FALSE AND encrypted_value IS NULL) OR (sensitive_flag = TRUE AND plain_value IS NULL AND encrypted_value IS NOT NULL AND encrypted_value LIKE 'enc:v1:%'))
);

CREATE TABLE mate_agent_graph_api_key (
    id BIGINT NOT NULL PRIMARY KEY,
    workspace_id BIGINT NOT NULL,
    name VARCHAR(128) NOT NULL,
    key_hash VARCHAR(64) NOT NULL,
    scopes VARCHAR(512) NOT NULL,
    expires_at TIMESTAMP,
    revoked_at TIMESTAMP,
    last_used_at TIMESTAMP,
    created_by BIGINT NOT NULL,
    create_time TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    update_time TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE (workspace_id, id),
    UNIQUE (key_hash),
    CHECK (CHAR_LENGTH(key_hash) = 64)
);
CREATE INDEX ix_ag_keys ON mate_agent_graph_api_key (workspace_id, revoked_at);

CREATE TABLE mate_agent_graph_api_binding (
    id BIGINT NOT NULL PRIMARY KEY,
    workspace_id BIGINT NOT NULL,
    api_key_id BIGINT NOT NULL,
    graph_id BIGINT NOT NULL,
    scopes VARCHAR(512) NOT NULL,
    created_by BIGINT NOT NULL,
    create_time TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    update_time TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE (workspace_id, api_key_id, graph_id),
    FOREIGN KEY (workspace_id, api_key_id) REFERENCES mate_agent_graph_api_key (workspace_id, id),
    FOREIGN KEY (workspace_id, graph_id) REFERENCES mate_agent_graph (workspace_id, id)
);
CREATE INDEX ix_ag_bindings ON mate_agent_graph_api_binding (workspace_id, graph_id);

-- Resolve the two optional back-references after creating their targets.
ALTER TABLE mate_agent_graph ADD CONSTRAINT fk_ag_latest_revision
    FOREIGN KEY (workspace_id, id, latest_revision_id)
    REFERENCES mate_agent_graph_revision (workspace_id, graph_id, id);
ALTER TABLE mate_agent_graph_conversation ADD CONSTRAINT fk_ag_current_run
    FOREIGN KEY (workspace_id, id, current_run_id)
    REFERENCES mate_agent_graph_run (workspace_id, conversation_id, id);
