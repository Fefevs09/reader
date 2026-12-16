CREATE TABLE trash_empty_tokens (
    token_hash CHAR(64) PRIMARY KEY,
    owner_user_id UUID NOT NULL REFERENCES reader_users(id) ON DELETE CASCADE,
    max_trash_seq BIGINT NOT NULL,
    item_count INTEGER NOT NULL CHECK (item_count >= 0),
    expires_at TIMESTAMP WITH TIME ZONE NOT NULL
);
CREATE INDEX trash_empty_tokens_expiry ON trash_empty_tokens(expires_at);
