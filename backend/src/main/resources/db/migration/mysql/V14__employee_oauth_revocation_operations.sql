ALTER TABLE emp_employee_oauth_revocation
    ADD COLUMN last_attempt_at DATETIME(6),
    ADD COLUMN last_result VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin,
    ADD COLUMN reconciled_at DATETIME(6),
    ADD COLUMN reconciled_by VARCHAR(63) CHARACTER SET ascii COLLATE ascii_bin,
    ADD COLUMN reconciliation_request_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin,
    ADD COLUMN reconciliation_reference VARCHAR(120) CHARACTER SET ascii COLLATE ascii_bin,
    ADD INDEX emp_employee_oauth_revocation_tenant (tenant, id),
    ADD INDEX emp_employee_oauth_revocation_tenant_state (tenant, state, id);
