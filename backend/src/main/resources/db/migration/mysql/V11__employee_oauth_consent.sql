ALTER TABLE emp_employee_execution_account
    MODIFY credential_ref VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NULL,
    ADD COLUMN oauth_tokens BLOB,
    ADD COLUMN oauth_provider_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin,
    ADD COLUMN oauth_ended VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin,
    ADD COLUMN oauth_access_expires_at DATETIME(6),
    ADD COLUMN oauth_renew_after DATETIME(6),
    ADD COLUMN oauth_refresh_expires_at DATETIME(6),
    ADD COLUMN oauth_state_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin,
    ADD COLUMN oauth_challenge BLOB,
    ADD COLUMN oauth_state_expires_at DATETIME(6);
