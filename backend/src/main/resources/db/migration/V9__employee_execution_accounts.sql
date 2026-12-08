CREATE TABLE emp_employee_execution_account (
    tenant VARCHAR(63) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    connection_key VARCHAR(63) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    subject VARCHAR(63) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    issuer VARCHAR(255) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    client_id VARCHAR(255) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    account VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    credential_ref VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    connection_binding CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    assets JSON NOT NULL,
    expires_at DATETIME(6) NOT NULL,
    PRIMARY KEY (tenant, connection_key, subject),
    UNIQUE (tenant, connection_key, account),
    UNIQUE (tenant, connection_key, credential_ref),
    FOREIGN KEY (tenant,subject) REFERENCES emp_subject(tenant,slug)
) ENGINE=InnoDB;

ALTER TABLE emp_write_request
    ADD COLUMN employee_grant_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin,
    ADD COLUMN employee_principal CHAR(64) CHARACTER SET ascii COLLATE ascii_bin,
    ADD COLUMN execution_account VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin;
