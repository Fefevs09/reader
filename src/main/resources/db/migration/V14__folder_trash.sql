ALTER TABLE folders ADD COLUMN deleted_at TIMESTAMP WITH TIME ZONE;
ALTER TABLE folders ADD COLUMN trash_root_id UUID;
ALTER TABLE folders ADD COLUMN trash_seq BIGINT;
ALTER TABLE folders ADD CONSTRAINT folders_trash_triple CHECK (
    (deleted_at IS NULL AND trash_root_id IS NULL AND trash_seq IS NULL)
    OR (deleted_at IS NOT NULL AND trash_root_id IS NOT NULL AND trash_seq IS NOT NULL)
);
CREATE INDEX folders_trash_idx ON folders(owner_user_id, trash_root_id);
CREATE INDEX folders_purge_idx ON folders(deleted_at);
