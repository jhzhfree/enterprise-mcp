ALTER TABLE emp_subject ADD COLUMN enabled BOOLEAN NOT NULL DEFAULT TRUE;

CREATE TABLE emp_external_identity (
    tenant VARCHAR(63) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    identity_hash BINARY(32) NOT NULL,
    subject VARCHAR(63) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    PRIMARY KEY (tenant, identity_hash),
    INDEX (tenant, subject),
    FOREIGN KEY (tenant, subject) REFERENCES emp_subject(tenant, slug)
) ENGINE=InnoDB;

CREATE TABLE emp_dpop_replay (
    proof_hash BINARY(32) NOT NULL PRIMARY KEY,
    expires_at DATETIME(6) NOT NULL,
    INDEX (expires_at)
) ENGINE=InnoDB;
