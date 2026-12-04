CREATE TABLE reader_users (
    id UUID PRIMARY KEY,
    email VARCHAR(320) NOT NULL UNIQUE,
    password_hash VARCHAR(255),
    email_verified BOOLEAN NOT NULL DEFAULT FALSE,
    display_name VARCHAR(200),
    CONSTRAINT reader_users_email_normalized CHECK (email = LOWER(email))
);

CREATE TABLE external_identities (
    id UUID PRIMARY KEY,
    user_id UUID NOT NULL REFERENCES reader_users(id) ON DELETE CASCADE,
    provider VARCHAR(32) NOT NULL,
    subject VARCHAR(255) NOT NULL,
    CONSTRAINT external_identity_unique UNIQUE (provider, subject)
);

CREATE TABLE auth_sessions (
    id UUID PRIMARY KEY,
    user_id UUID NOT NULL REFERENCES reader_users(id) ON DELETE CASCADE,
    access_hash CHAR(64) NOT NULL UNIQUE,
    refresh_hash CHAR(64) NOT NULL UNIQUE,
    authenticated_at TIMESTAMP WITH TIME ZONE NOT NULL,
    access_expires_at TIMESTAMP WITH TIME ZONE NOT NULL,
    idle_expires_at TIMESTAMP WITH TIME ZONE NOT NULL,
    absolute_expires_at TIMESTAMP WITH TIME ZONE NOT NULL,
    revoked_at TIMESTAMP WITH TIME ZONE
);

CREATE TABLE used_refresh_tokens (
    token_hash CHAR(64) PRIMARY KEY,
    session_id UUID NOT NULL REFERENCES auth_sessions(id) ON DELETE CASCADE,
    used_at TIMESTAMP WITH TIME ZONE NOT NULL
);

CREATE TABLE auth_challenges (
    id UUID PRIMARY KEY,
    user_id UUID REFERENCES reader_users(id) ON DELETE CASCADE,
    purpose VARCHAR(32) NOT NULL,
    token_hash CHAR(64) NOT NULL UNIQUE,
    expires_at TIMESTAMP WITH TIME ZONE NOT NULL,
    consumed_at TIMESTAMP WITH TIME ZONE,
    CONSTRAINT auth_challenge_purpose CHECK (purpose IN ('EMAIL_VERIFICATION', 'PASSWORD_RESET', 'GOOGLE_NONCE', 'GOOGLE_EMAIL_CONFIRMATION'))
);

ALTER TABLE notes ALTER COLUMN owner DROP NOT NULL;
ALTER TABLE notes ADD COLUMN owner_user_id UUID REFERENCES reader_users(id) ON DELETE CASCADE;
ALTER TABLE notes ADD CONSTRAINT notes_exactly_one_owner CHECK (
    (owner IS NOT NULL AND owner_user_id IS NULL) OR (owner IS NULL AND owner_user_id IS NOT NULL)
);
CREATE INDEX notes_user_owner_idx ON notes(owner_user_id, id);
