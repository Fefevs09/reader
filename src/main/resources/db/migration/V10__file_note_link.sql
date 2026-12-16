ALTER TABLE reader_files ADD COLUMN note_id UUID REFERENCES notes(id) ON DELETE SET NULL;
CREATE INDEX reader_files_owner_note ON reader_files(owner_id, note_id);
