-- Access tokens for AI assistants (Claude, ChatGPT, Cursor...) that connect to TrulyApply's MCP server at /mcp.
-- Like extension tokens: shown once when created, only the hash is stored, removed with the account.
CREATE TABLE mcp_tokens (
    id            UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    token_hash    TEXT NOT NULL UNIQUE,
    user_id       UUID NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    label         TEXT NOT NULL,
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    last_used_at  TIMESTAMPTZ
);
CREATE INDEX mcp_tokens_user_idx ON mcp_tokens (user_id);
