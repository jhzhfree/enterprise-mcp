-- Initial SQLite schema, equivalent to the MySQL schema after V20.
-- UTC timestamps use fixed-width microseconds for ordered comparisons.
CREATE TABLE emp_tenant (
    slug TEXT NOT NULL PRIMARY KEY,
    name TEXT NOT NULL
) STRICT;

CREATE TABLE emp_subject (
    tenant TEXT NOT NULL,
    slug TEXT NOT NULL,
    name TEXT NOT NULL,
    role TEXT NOT NULL CHECK (role IN ('AUTHOR', 'REVIEWER', 'AUDITOR', 'AGENT')),
    created_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%d %H:%M:%f','now') || '000'),
    enabled INTEGER NOT NULL DEFAULT TRUE CHECK (enabled IN (0, 1)),
    PRIMARY KEY (tenant, slug),
    FOREIGN KEY (tenant) REFERENCES emp_tenant(slug)
) STRICT;

CREATE TABLE emp_key (
    id TEXT NOT NULL PRIMARY KEY,
    tenant TEXT NOT NULL,
    subject TEXT NOT NULL,
    digest BLOB NOT NULL CHECK (length(digest) = 32),
    expires_at TEXT NOT NULL,
    revoked_at TEXT,
    created_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%d %H:%M:%f','now') || '000'),
    FOREIGN KEY (tenant, subject) REFERENCES emp_subject(tenant, slug)
) STRICT;
CREATE INDEX emp_key_subject_created ON emp_key(tenant, subject, created_at);

CREATE TABLE emp_service (
    tenant TEXT NOT NULL,
    slug TEXT NOT NULL,
    draft TEXT NOT NULL CHECK (json_valid(draft)),
    draft_version INTEGER NOT NULL DEFAULT 0,
    active_release TEXT,
    activation_epoch INTEGER NOT NULL DEFAULT 0,
    policy_epoch INTEGER NOT NULL DEFAULT 0,
    suspended INTEGER NOT NULL DEFAULT FALSE CHECK (suspended IN (0, 1)),
    updated_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%d %H:%M:%f','now') || '000'),
    PRIMARY KEY (tenant, slug),
    FOREIGN KEY (tenant) REFERENCES emp_tenant(slug),
    FOREIGN KEY (tenant, slug, active_release) REFERENCES emp_release(tenant, service, id)
) STRICT;

CREATE TABLE emp_test_report (
    tenant TEXT NOT NULL,
    service TEXT NOT NULL,
    id TEXT NOT NULL,
    draft_version INTEGER,
    manifest_hash TEXT NOT NULL,
    cases TEXT NOT NULL CHECK (json_valid(cases)),
    passed INTEGER NOT NULL CHECK (passed IN (0, 1)),
    created_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%d %H:%M:%f','now') || '000'),
    source_release_id TEXT,
    PRIMARY KEY (tenant, service, id),
    FOREIGN KEY (tenant, service) REFERENCES emp_service(tenant, slug),
    FOREIGN KEY (tenant, service, source_release_id) REFERENCES emp_release(tenant, service, id),
    CHECK ((draft_version IS NOT NULL AND source_release_id IS NULL)
        OR (draft_version IS NULL AND source_release_id IS NOT NULL))
) STRICT;
CREATE INDEX emp_test_report_latest ON emp_test_report(tenant, service, draft_version, created_at, id);

CREATE TABLE emp_release (
    tenant TEXT NOT NULL,
    service TEXT NOT NULL,
    id TEXT NOT NULL,
    version TEXT NOT NULL,
    manifest TEXT NOT NULL CHECK (json_valid(manifest)),
    manifest_hash TEXT NOT NULL,
    base_epoch INTEGER NOT NULL,
    report_id TEXT NOT NULL,
    author TEXT NOT NULL,
    summary TEXT NOT NULL,
    state TEXT NOT NULL DEFAULT 'CANDIDATE' CHECK (state IN ('CANDIDATE', 'APPROVED', 'REJECTED')),
    reviewer TEXT,
    review_note TEXT,
    created_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%d %H:%M:%f','now') || '000'),
    PRIMARY KEY (tenant, service, id),
    UNIQUE (tenant, service, version),
    FOREIGN KEY (tenant, service, report_id) REFERENCES emp_test_report(tenant, service, id),
    FOREIGN KEY (tenant, author) REFERENCES emp_subject(tenant, slug),
    FOREIGN KEY (tenant, reviewer) REFERENCES emp_subject(tenant, slug)
) STRICT;
CREATE INDEX emp_release_created ON emp_release(tenant, service, created_at, id);

CREATE TABLE emp_activation (
    tenant TEXT NOT NULL,
    service TEXT NOT NULL,
    epoch INTEGER NOT NULL,
    release_id TEXT NOT NULL,
    previous_id TEXT,
    actor TEXT NOT NULL,
    action TEXT NOT NULL,
    reason TEXT NOT NULL,
    created_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%d %H:%M:%f','now') || '000'),
    PRIMARY KEY (tenant, service, epoch),
    FOREIGN KEY (tenant, service, release_id) REFERENCES emp_release(tenant, service, id),
    FOREIGN KEY (tenant, service, previous_id) REFERENCES emp_release(tenant, service, id),
    FOREIGN KEY (tenant, actor) REFERENCES emp_subject(tenant, slug)
) STRICT;
CREATE INDEX emp_activation_release ON emp_activation(tenant, service, release_id);

CREATE TABLE emp_grant (
    tenant TEXT NOT NULL,
    service TEXT NOT NULL,
    subject TEXT NOT NULL,
    policy TEXT NOT NULL CHECK (json_valid(policy)),
    PRIMARY KEY (tenant, service, subject),
    FOREIGN KEY (tenant, service) REFERENCES emp_service(tenant, slug),
    FOREIGN KEY (tenant, subject) REFERENCES emp_subject(tenant, slug)
) STRICT;

CREATE TABLE emp_audit (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    tenant TEXT NOT NULL,
    subject TEXT NOT NULL,
    request_id TEXT NOT NULL,
    service TEXT,
    release_id TEXT,
    action TEXT NOT NULL,
    target TEXT NOT NULL DEFAULT '',
    result TEXT NOT NULL,
    duration_ms INTEGER NOT NULL DEFAULT 0,
    created_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%d %H:%M:%f','now') || '000'),
    FOREIGN KEY (tenant, subject) REFERENCES emp_subject(tenant, slug)
) STRICT;
CREATE INDEX emp_audit_tenant ON emp_audit(tenant, id);
CREATE INDEX emp_audit_service ON emp_audit(tenant, service, id);
CREATE INDEX idx_audit_tenant_request ON emp_audit(tenant, request_id, id);
CREATE INDEX idx_audit_tenant_time ON emp_audit(tenant, created_at, id);
CREATE INDEX idx_audit_write_timeline ON emp_audit(tenant, service, target, id);

CREATE TABLE emp_external_identity (
    tenant TEXT NOT NULL,
    identity_hash BLOB NOT NULL CHECK (length(identity_hash) = 32),
    subject TEXT NOT NULL,
    managed_workload INTEGER NOT NULL DEFAULT FALSE CHECK (managed_workload IN (0, 1)),
    registration_id TEXT,
    managed_issuer TEXT,
    managed_client_id TEXT,
    PRIMARY KEY (tenant, identity_hash),
    FOREIGN KEY (tenant, subject) REFERENCES emp_subject(tenant, slug)
) STRICT;
CREATE UNIQUE INDEX workload_registration ON emp_external_identity(tenant, subject, registration_id);

CREATE TABLE emp_dpop_replay (
    proof_hash BLOB NOT NULL PRIMARY KEY CHECK (length(proof_hash) = 32),
    expires_at TEXT NOT NULL
) STRICT;
CREATE INDEX emp_dpop_replay_expiry ON emp_dpop_replay(expires_at);

CREATE TABLE emp_business_connection_state (
    tenant TEXT NOT NULL,
    connection_key TEXT NOT NULL,
    enabled INTEGER NOT NULL DEFAULT TRUE CHECK (enabled IN (0, 1)),
    epoch INTEGER NOT NULL DEFAULT 0,
    PRIMARY KEY (tenant, connection_key)
) STRICT;

CREATE TABLE emp_employee_execution_account (
    tenant TEXT NOT NULL,
    connection_key TEXT NOT NULL,
    subject TEXT NOT NULL,
    id TEXT NOT NULL,
    issuer TEXT NOT NULL,
    client_id TEXT NOT NULL,
    account TEXT NOT NULL,
    credential_ref TEXT,
    connection_binding TEXT NOT NULL,
    assets TEXT NOT NULL CHECK (json_valid(assets)),
    expires_at TEXT NOT NULL,
    workload_generation TEXT,
    oauth_tokens BLOB,
    oauth_provider_hash TEXT,
    oauth_ended TEXT,
    oauth_access_expires_at TEXT,
    oauth_renew_after TEXT,
    oauth_refresh_expires_at TEXT,
    oauth_state_hash TEXT,
    oauth_challenge BLOB,
    oauth_state_expires_at TEXT,
    oauth_policy_check_at TEXT,
    PRIMARY KEY (tenant, connection_key, subject),
    UNIQUE (tenant, connection_key, account),
    UNIQUE (tenant, connection_key, credential_ref),
    FOREIGN KEY (tenant, subject) REFERENCES emp_subject(tenant, slug)
) STRICT;
CREATE INDEX emp_employee_oauth_policy_due ON emp_employee_execution_account(oauth_policy_check_at, oauth_provider_hash);

CREATE TABLE emp_employee_oauth_revocation (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    grant_id TEXT NOT NULL UNIQUE,
    tenant TEXT NOT NULL,
    connection_key TEXT NOT NULL,
    subject TEXT NOT NULL,
    account TEXT NOT NULL,
    requested_by TEXT NOT NULL,
    request_id TEXT NOT NULL,
    provider_hash TEXT NOT NULL,
    refresh_token BLOB,
    state TEXT NOT NULL,
    attempts INTEGER NOT NULL DEFAULT 0,
    next_attempt_at TEXT NOT NULL,
    deadline_at TEXT NOT NULL,
    lease_token TEXT,
    lease_until TEXT,
    last_attempt_at TEXT,
    last_result TEXT,
    reconciled_at TEXT,
    reconciled_by TEXT,
    reconciliation_request_id TEXT,
    reconciliation_reference TEXT
) STRICT;
CREATE INDEX emp_employee_oauth_revocation_due ON emp_employee_oauth_revocation(state, next_attempt_at, id);
CREATE INDEX emp_employee_oauth_revocation_subject ON emp_employee_oauth_revocation(tenant, connection_key, subject, state);
CREATE INDEX emp_employee_oauth_revocation_account ON emp_employee_oauth_revocation(tenant, connection_key, account, state);
CREATE INDEX emp_employee_oauth_revocation_tenant ON emp_employee_oauth_revocation(tenant, id);
CREATE INDEX emp_employee_oauth_revocation_tenant_state ON emp_employee_oauth_revocation(tenant, state, id);

CREATE TABLE emp_write_request (
    seq INTEGER PRIMARY KEY AUTOINCREMENT,
    id TEXT NOT NULL UNIQUE,
    tenant TEXT NOT NULL,
    service TEXT NOT NULL,
    subject TEXT NOT NULL,
    idempotency_key TEXT NOT NULL,
    tool TEXT NOT NULL,
    operation TEXT NOT NULL,
    release_id TEXT NOT NULL,
    activation_epoch INTEGER NOT NULL,
    policy_epoch INTEGER NOT NULL,
    payload_hash TEXT NOT NULL,
    arguments_encrypted BLOB NOT NULL,
    result_encrypted BLOB,
    state TEXT NOT NULL DEFAULT 'PENDING' CHECK (state IN (
        'PENDING','APPROVED','REJECTED','EXECUTING','SUCCEEDED','UNKNOWN','RECONCILED','WITHDRAWN')),
    reviewer TEXT,
    review_note TEXT,
    reconciled_by TEXT,
    reconciliation TEXT,
    reconciliation_note TEXT,
    expires_at TEXT NOT NULL,
    created_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%d %H:%M:%f','now') || '000'),
    updated_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%d %H:%M:%f','now') || '000'),
    started_at TEXT,
    connection_key TEXT,
    connection_epoch INTEGER NOT NULL DEFAULT 0,
    employee_grant_id TEXT,
    employee_principal TEXT,
    execution_account TEXT,
    reconciliation_requested_at TEXT,
    UNIQUE (tenant, service, subject, idempotency_key),
    FOREIGN KEY (tenant, service, release_id) REFERENCES emp_release(tenant, service, id),
    FOREIGN KEY (tenant, subject) REFERENCES emp_subject(tenant, slug),
    FOREIGN KEY (tenant, reviewer) REFERENCES emp_subject(tenant, slug),
    FOREIGN KEY (tenant, reconciled_by) REFERENCES emp_subject(tenant, slug)
) STRICT;
CREATE INDEX emp_write_request_service ON emp_write_request(tenant, service, seq);
CREATE INDEX emp_write_request_subject ON emp_write_request(tenant, service, subject, state, expires_at);
CREATE INDEX idx_write_request_tenant_state_seq ON emp_write_request(tenant, state, seq);
