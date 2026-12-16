ALTER TABLE reader_users ADD COLUMN trash_seq BIGINT NOT NULL DEFAULT 0;
ALTER TABLE notes ADD COLUMN deleted_at TIMESTAMP WITH TIME ZONE;
ALTER TABLE notes ADD COLUMN trash_seq BIGINT;
ALTER TABLE notes ADD CONSTRAINT notes_trash_pair CHECK (
    (deleted_at IS NULL AND trash_seq IS NULL) OR (deleted_at IS NOT NULL AND trash_seq IS NOT NULL)
);
CREATE INDEX notes_trash_idx ON notes(owner_user_id, deleted_at, id);
CREATE INDEX notes_purge_idx ON notes(deleted_at);
