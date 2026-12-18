CREATE TABLE emp_tenant (
    slug VARCHAR(63) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    name VARCHAR(120) NOT NULL
) ENGINE=InnoDB;

CREATE TABLE emp_subject (
    tenant VARCHAR(63) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    slug VARCHAR(63) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    name VARCHAR(120) NOT NULL,
    role VARCHAR(12) CHARACTER SET ascii NOT NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (tenant, slug),
    FOREIGN KEY (tenant) REFERENCES emp_tenant(slug),
    CHECK (role IN ('AUTHOR', 'REVIEWER', 'AUDITOR', 'AGENT'))
) ENGINE=InnoDB;

CREATE TABLE emp_key (
    id CHAR(32) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    tenant VARCHAR(63) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    subject VARCHAR(63) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    digest BINARY(32) NOT NULL,
    expires_at DATETIME(6) NOT NULL,
    revoked_at DATETIME(6),
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    INDEX (tenant, subject, created_at),
    FOREIGN KEY (tenant, subject) REFERENCES emp_subject(tenant, slug)
) ENGINE=InnoDB;

CREATE TABLE emp_service (
    tenant VARCHAR(63) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    slug VARCHAR(63) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    draft JSON NOT NULL,
    draft_version BIGINT NOT NULL DEFAULT 0,
    active_release CHAR(36) CHARACTER SET ascii COLLATE ascii_bin,
    activation_epoch BIGINT NOT NULL DEFAULT 0,
    policy_epoch BIGINT NOT NULL DEFAULT 0,
    suspended BOOLEAN NOT NULL DEFAULT FALSE,
    updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (tenant, slug),
    FOREIGN KEY (tenant) REFERENCES emp_tenant(slug)
) ENGINE=InnoDB;

CREATE TABLE emp_test_report (
    tenant VARCHAR(63) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    service VARCHAR(63) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    draft_version BIGINT NOT NULL,
    manifest_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    cases JSON NOT NULL,
    passed BOOLEAN NOT NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (tenant, service, id),
    FOREIGN KEY (tenant, service) REFERENCES emp_service(tenant, slug)
) ENGINE=InnoDB;

CREATE TABLE emp_release (
    tenant VARCHAR(63) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    service VARCHAR(63) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    version VARCHAR(40) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    manifest JSON NOT NULL,
    manifest_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    base_epoch BIGINT NOT NULL,
    report_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    author VARCHAR(63) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    summary VARCHAR(400) NOT NULL,
    state VARCHAR(12) CHARACTER SET ascii NOT NULL DEFAULT 'CANDIDATE',
    reviewer VARCHAR(63) CHARACTER SET ascii COLLATE ascii_bin,
    review_note VARCHAR(400),
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (tenant, service, id),
    UNIQUE (tenant, service, version),
    INDEX (tenant, service, created_at, id),
    FOREIGN KEY (tenant, service, report_id) REFERENCES emp_test_report(tenant, service, id),
    FOREIGN KEY (tenant, author) REFERENCES emp_subject(tenant, slug),
    FOREIGN KEY (tenant, reviewer) REFERENCES emp_subject(tenant, slug),
    CHECK (state IN ('CANDIDATE', 'APPROVED', 'REJECTED'))
) ENGINE=InnoDB;

ALTER TABLE emp_service
    ADD CONSTRAINT fk_active_release FOREIGN KEY (tenant, slug, active_release)
    REFERENCES emp_release(tenant, service, id);

CREATE TABLE emp_activation (
    tenant VARCHAR(63) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    service VARCHAR(63) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    epoch BIGINT NOT NULL,
    release_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    previous_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin,
    actor VARCHAR(63) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    action VARCHAR(12) CHARACTER SET ascii NOT NULL,
    reason VARCHAR(400) NOT NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (tenant, service, epoch),
    INDEX (tenant, service, release_id),
    FOREIGN KEY (tenant, service, release_id) REFERENCES emp_release(tenant, service, id),
    FOREIGN KEY (tenant, service, previous_id) REFERENCES emp_release(tenant, service, id),
    FOREIGN KEY (tenant, actor) REFERENCES emp_subject(tenant, slug)
) ENGINE=InnoDB;

CREATE TABLE emp_grant (
    tenant VARCHAR(63) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    service VARCHAR(63) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    subject VARCHAR(63) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    policy JSON NOT NULL,
    PRIMARY KEY (tenant, service, subject),
    FOREIGN KEY (tenant, service) REFERENCES emp_service(tenant, slug),
    FOREIGN KEY (tenant, subject) REFERENCES emp_subject(tenant, slug)
) ENGINE=InnoDB;

CREATE TABLE emp_audit (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    tenant VARCHAR(63) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    subject VARCHAR(63) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    request_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    service VARCHAR(63) CHARACTER SET ascii COLLATE ascii_bin,
    release_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin,
    action VARCHAR(36) CHARACTER SET ascii NOT NULL,
    target VARCHAR(220) NOT NULL DEFAULT '',
    result VARCHAR(40) CHARACTER SET ascii NOT NULL,
    duration_ms BIGINT NOT NULL DEFAULT 0,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    INDEX (tenant, id),
    INDEX (tenant, service, id),
    FOREIGN KEY (tenant, subject) REFERENCES emp_subject(tenant, slug)
) ENGINE=InnoDB;
