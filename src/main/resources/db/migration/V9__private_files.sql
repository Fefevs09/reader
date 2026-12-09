CREATE TABLE reader_files (
    id UUID PRIMARY KEY,
    owner_id UUID NOT NULL REFERENCES reader_users(id),
    category VARCHAR(16) NOT NULL,
    media_type VARCHAR(32) NOT NULL,
    byte_size BIGINT NOT NULL CHECK (byte_size > 0),
    sha256 CHAR(64) NOT NULL,
    source_id UUID REFERENCES reader_files(id) ON DELETE SET NULL,
    state VARCHAR(16) NOT NULL CHECK (state IN ('PENDING','FINALIZING','READY')),
    stage_key VARCHAR(100) UNIQUE,
    final_key VARCHAR(100) NOT NULL UNIQUE,
    expires_at TIMESTAMP WITH TIME ZONE NOT NULL,
    lease_until TIMESTAMP WITH TIME ZONE NOT NULL
);
CREATE INDEX reader_files_owner ON reader_files(owner_id);
CREATE INDEX reader_files_expiry ON reader_files(state, lease_until);
CREATE TABLE file_deletions (
    object_key VARCHAR(100) PRIMARY KEY,
    delete_after TIMESTAMP WITH TIME ZONE NOT NULL
);
