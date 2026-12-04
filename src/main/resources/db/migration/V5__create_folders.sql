CREATE TABLE folders (
    id UUID PRIMARY KEY,
    owner_user_id UUID NOT NULL REFERENCES reader_users(id) ON DELETE CASCADE,
    parent_id UUID,
    name VARCHAR(200) NOT NULL,
    CONSTRAINT folders_owner_id_unique UNIQUE (owner_user_id, id),
    CONSTRAINT folders_not_own_parent CHECK (parent_id IS NULL OR parent_id <> id),
    CONSTRAINT folders_parent_same_owner FOREIGN KEY (owner_user_id, parent_id)
        REFERENCES folders(owner_user_id, id) ON DELETE CASCADE
);

CREATE INDEX folders_owner_name_idx ON folders(owner_user_id, name, id);
CREATE INDEX folders_parent_idx ON folders(owner_user_id, parent_id, id);
