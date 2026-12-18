ALTER TABLE emp_write_request
    DROP CHECK emp_write_request_chk_1,
    ADD CONSTRAINT emp_write_request_state_chk
        CHECK (state IN ('PENDING','APPROVED','REJECTED','EXECUTING','SUCCEEDED','UNKNOWN','RECONCILED','WITHDRAWN'));
