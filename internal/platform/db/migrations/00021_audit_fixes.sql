-- +goose Up
-- Stored files nothing points to any more, and since when: they are kept for a week from then,
-- so a backup of the database is still complete with the files copied after it.
CREATE TABLE orphan_blobs (
    blob_key text PRIMARY KEY,
    since    timestamptz NOT NULL DEFAULT now()
);

-- Tokens now need the "account" permission to change the account. The Android app's have it.
UPDATE api_tokens SET scopes = array_append(scopes, 'account')
WHERE name LIKE 'Docveta Android (%' AND 'documents:write' = ANY(scopes) AND NOT 'account' = ANY(scopes);

-- +goose Down
UPDATE api_tokens SET scopes = array_remove(scopes, 'account');
DROP TABLE orphan_blobs;
