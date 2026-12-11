ALTER TABLE emp_audit
    ADD INDEX idx_audit_write_timeline (tenant, service, target, id),
    ALGORITHM=INPLACE,
    LOCK=NONE;
