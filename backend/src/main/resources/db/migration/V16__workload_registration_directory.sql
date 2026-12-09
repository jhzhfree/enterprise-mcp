ALTER TABLE emp_external_identity
    ADD COLUMN registration_id CHAR(32) CHARACTER SET ascii COLLATE ascii_bin,
    ADD COLUMN managed_issuer VARCHAR(512),
    ADD COLUMN managed_client_id CHAR(42) CHARACTER SET ascii COLLATE ascii_bin,
    ADD UNIQUE INDEX workload_registration (tenant, subject, registration_id);

UPDATE emp_external_identity
SET registration_id=LOWER(HEX(RANDOM_BYTES(16)))
WHERE managed_workload;
