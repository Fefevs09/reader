ALTER TABLE auth_challenges ADD COLUMN pending_subject VARCHAR(255);
ALTER TABLE auth_challenges ADD COLUMN pending_email VARCHAR(320);
