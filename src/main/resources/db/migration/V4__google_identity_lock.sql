CREATE TABLE google_identity_lock (
    id INTEGER PRIMARY KEY,
    CONSTRAINT google_identity_lock_singleton CHECK (id = 1)
);
INSERT INTO google_identity_lock (id) VALUES (1);
