ALTER TABLE emp_test_report
    MODIFY COLUMN draft_version BIGINT NULL,
    ADD COLUMN source_release_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
    ADD CONSTRAINT fk_test_report_source_release
        FOREIGN KEY (tenant, service, source_release_id) REFERENCES emp_release(tenant, service, id),
    ADD CONSTRAINT ck_test_report_source CHECK (
        (draft_version IS NOT NULL AND source_release_id IS NULL)
        OR (draft_version IS NULL AND source_release_id IS NOT NULL)
    );
