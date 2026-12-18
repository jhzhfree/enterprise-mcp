ALTER TABLE emp_employee_execution_account
    ADD COLUMN oauth_policy_check_at DATETIME(6),
    ADD INDEX emp_employee_oauth_policy_due (oauth_policy_check_at, oauth_provider_hash);
