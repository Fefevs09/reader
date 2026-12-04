ALTER TABLE folders ADD COLUMN color VARCHAR(7);
ALTER TABLE folders ADD COLUMN icon VARCHAR(32);
ALTER TABLE folders ADD COLUMN sort_position INTEGER;

MERGE INTO folders target
USING (
    SELECT id, ROW_NUMBER() OVER (PARTITION BY owner_user_id, parent_id ORDER BY name, id) - 1 AS pos
    FROM folders
) source
ON target.id = source.id
WHEN MATCHED THEN UPDATE SET sort_position = source.pos;

ALTER TABLE folders ALTER COLUMN sort_position SET NOT NULL;
ALTER TABLE folders ADD CONSTRAINT folders_sort_position_nonnegative CHECK (sort_position >= 0);
CREATE INDEX folders_owner_parent_position_idx ON folders(owner_user_id, parent_id, sort_position, id);
