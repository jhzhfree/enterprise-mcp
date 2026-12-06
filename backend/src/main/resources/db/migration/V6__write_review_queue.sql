ALTER TABLE emp_write_request
    ADD INDEX idx_write_request_tenant_state_seq (tenant, state, seq),
    ALGORITHM=INPLACE,
    LOCK=NONE;
