ALTER TABLE emp_audit
    ADD INDEX idx_audit_tenant_request (tenant, request_id, id),
    ADD INDEX idx_audit_tenant_time (tenant, created_at, id),
    ALGORITHM=INPLACE,
    LOCK=NONE;
